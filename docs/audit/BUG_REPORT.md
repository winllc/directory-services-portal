# Bug Report: Functional Correctness Findings

Audit date: 2026-12-12, revision `5792c26`. Paths are relative to `backend/src/main/java/com/winllc/dsp/` unless they start with `web/`, `shared/` or `deploy/`.

**Remediation status:** the findings below describe revision `5792c26`. Batch A fixed FE-01 and AUD-07, and Batch B fixed ENT-01. Batch C (item 2.3) made pages after the first reuse page one's result instead of reading the directory again; Batch G (item 2.4) fixed the functional side of ENT-08 (no access past 1000 matches, sorting an arbitrary subset): every page can be reached and holds its slice of the whole sorted search, sorted by the directory where it can, otherwise by the portal up to 10,000 matches, with "10,000+" shown beyond. Batch D fixed MET-07, FE-02, FE-03, FE-05, FE-06 and FE-13, and FE-08's session and license handling (downloads are still buffered in memory). Batch E fixed ENT-04, ENT-11, ENT-23, GRP-04, GRP-05, GRP-06, GRP-07, GRP-08, GRP-09, GRP-15, GRP-23 and GRP-25. For ENT-11 and GRP-15, the gap between the portal's read and its write is closed only where the directory supports the LDAP assertion control; GRP-07 covers changes made through the portal, not renames made directly in the directory. Batch F fixed ENT-12 (with CLU-07, which is in the Implementation log), ANA-09, CLU-06, AUD-10, AUD-11, AUD-17, HOOK-03, HOOK-04, JOB-03, JOB-05 and JOB-06; CLU-06, CLU-07, HOOK-03, JOB-05 and JOB-06 need PostgreSQL and were compiled, not run, here. Testing Batch G against a local OpenLDAP 2.6 found a defect that predates the audit: paged scans stopped at about half their limit there, cutting the list's own sort, exports, metrics and analysis jobs short. It was fixed in the same batch (Implementation log, Batch G). Running the PostgreSQL tests against a local server in Batch H found that Batch F's HOOK-03 change left a dead receiver's back-off from growing with the shared outbox (waiting deliveries came due before the one tried); Batch H fixed it. Batch K fixed CLU-02: an older replica that changes a shared document (the configuration, API tokens, webhooks, access requests, audit tokens) puts back the fields it doesn't read, matching list elements by `id`, `oid` or `name`, and refuses with 409 `configuration_newer` to change a configuration whose format is newer than it knows; list elements with no such key (static drop-down options) are not merged. Batch L fixed LIC-01 on the portal's side, leaving the vendor library unchanged: with the shared database, the time a server records is held to at most an hour past the database's clock, so one server's clock running ahead no longer moves the others' license checks; and an audited administrator reset (`POST /api/admin/license/clock-reset`, a button on the license page's new warning) puts a recorded time that ran ahead back to now, in both modes. In file mode, one server, the recorded time is not bounded and the reset is the way back. Batch M fixed FE-04, FE-12, ENT-22 and AUD-20. The browser now judges a field's pattern as the server does, or leaves it to the server's check on save when it can't translate the pattern exactly (back-references, `(?i)` and other Java-only constructs); one fixture runs through both. DNs are parsed as UnboundID parses them. End dates are read in UTC; malformed values are refused, including some that UnboundID's own decoder accepts. A renewal writes a generalized time where the schema says so. Stdout and the audit file get each server's events in order, from a thread of their own; with the shared database, an event in a caller's transaction goes out only once that transaction commits. Batch N found and fixed a defect of Batch B: the native package (`scripts/package.sh --target native`) no longer built, because the sign-in limit added to the container's nginx template was not rendered in the native site; it now gets the container's default of 60 a minute. Batch P (item 5.2) fixed ENT-15, ENT-16, ENT-18, ENT-20, ENT-21, GRP-16, GRP-17, GRP-19, MET-12, MET-13 and SEC-11. For ENT-16, grants already stored under a slug apply once saved again. For GRP-19, requests still name the user by login alone (the console's contract); the API warns at startup about a console system that serves several directories. MET-12 was tested with the embedded directory answering in ranges, not against Active Directory. Batch Q (item 5.1) fixed GRP-22: deciding up to 50 requests at once reads the group's owners once. Batch R (item 5.3) fixed FE-09, FE-10, FE-15 and FE-17 (its file-read half had been fixed in Batch D). For FE-15, a page past the end offers a button to the last page rather than moving there by itself. Batch S (item 5.4) fixed INF-06, INF-07, INF-08, MET-17, ANA-10, AUD-22 and HOOK-07's retry jitter, and documented MET-18 and HOOK-07's ordering in the README. For INF-07, every background job now carries the request that started it into its audit events, not only imports. For INF-08, the outcome stays success (the audit schema has no "partial") with severity warning and the reason "N of M rows failed". For MET-17, the definition's and form's versions were already in the cache key; the fix covers every other setting and the job layer's reuse. For AUD-22, the header is `X-Audit-Pruned-Through` and there is no 410. For ANA-10, comparison rows are still capped in scan order. Each fix has regression tests; see the Implementation log in [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md). The line numbers below refer to the audited revision.

**Severity:** Critical / High / Medium / Low / Informational, as defined in the audit brief.

**Confidence:**
- *Confirmed*: reproduced at runtime, or by conclusive code analysis that the lead auditor re-checked.
- *High confidence*: strong code evidence, no runtime validation.
- *Potential*: needs more information.

**Effort:** S is under 1 day, M is 1–3 days, L is more than 3 days.

**Format:**
- High findings use the full 20-field format.
- Medium findings use a condensed format that covers the same fields.
- Low and Informational findings are in tables.

Performance, security and frontend-performance findings are in their own reports and are only cross-referenced here.

## Summary

| ID | Title | Severity | Confidence | Effort |
|---|---|---|---|---|
| ENT-01 | Binary attributes (jpegPhoto, userCertificate) are written back as base64 text, so the data is corrupted | High | Confirmed (runtime) | M |
| FE-01 | A modal moves focus to its first field on every parent re-render, so typed text lands in the wrong field and wrong values are submitted | High | Confirmed (component test) | S |
| ENT-04 | The entry-expiry run silently ignores truncated searches, and one failure aborts the run, so sponsors are not notified | High | Confirmed (code) | M |
| ENT-08 | The entry list cannot reach entries past 1000 matches, and sorting covers an arbitrary subset (functional side; performance side in PERFORMANCE_REPORT) | High | Confirmed (measured) | L |
| LIC-01 | One forward clock jump on any replica permanently moves license evaluation forward (EXPIRED or READ_ONLY), with no automatic reset | High | High confidence (code) | M |
| ENT-11 | Entry updates read, modify and REPLACE without optimistic concurrency, so updates are lost | Medium | High confidence | M |
| ENT-12 | The config file is renamed into place without fsync or a backup, so a crash can leave an empty file that prevents startup | Medium | High confidence | S |
| MET-07 | Numeric histogram overflow (for example AD `accountExpires`) throws ArrayIndexOutOfBounds and fails the whole dashboard | Medium | Confirmed (code) | S |
| MET-12 | AD ranged retrieval is not followed: value counts stop silently at 1500 | Medium | High confidence | M |
| FE-02 | `useJob` polls once a second forever after a 404; job polling continues in hidden tabs | Medium | Confirmed (trace) | S |
| FE-03 | ImportDialog stays interactive during an import, so the result is lost and a duplicate import is possible | Medium | High confidence | S |
| FE-04 | Client and server validate form patterns with different regex engines, so valid input is blocked in the browser | Medium | Confirmed (Node vs Java) | M |
| FE-05 | Directory search select: Enter picks a result from the previous query, storing the wrong DN | Medium | High confidence | S |
| GRP-04 | Governed access request is sent to the console before the duplicate and cap checks, leaving orphan or duplicate console requests | Medium | Confirmed (code) | M |
| GRP-05 | Governed requests are only refreshed when the requester opens "My requests"; unknown or 404 states stay pending forever | Medium | Confirmed (code) | M |
| GRP-06 | Expiry job deletes all end dates of a group on any 404 (filter, base DN or transient change), making limited memberships permanent | Medium | High confidence | S |
| GRP-07 | Member changes outside group access (editor, bulk, integration API, renames) never update end dates | Medium | Confirmed (code) | M |
| GRP-08 | Rollback after a failed membership change deletes the new end date even when LDAP applied the change | Medium | High confidence | S |
| GRP-09 | Owner checks for reviewing are truncated (first 50 user groups, 1000 owned groups), so owners cannot see or decide requests | Medium | Confirmed (code) | M |
| AUD-10 | `verify()` reads the head after scanning, so concurrent appends produce a false "Broken" ALERT that is forwarded to the SIEM | Medium | Confirmed (code) | S |
| AUD-11 | Retention stops at the first non-prunable event (future-dated, or a dead forwarder); far-future month file | Medium | Confirmed (code) | S–M |
| AUD-07 | Forwarder restart race: an old thread keeps looping, giving duplicate delivery and cursor regression | Medium | High confidence | S |
| JOB-03 | Cancel never cancels the Future: cancelled queued jobs keep their payload in an unbounded queue | Medium | High confidence | S |
| JOB-05 | `JobMirror.published` leaks entries for jobs evicted by the 500-job cap | Medium | Confirmed (code) | S |
| JOB-06 | `resultPublished` is set before the DB write, so one failure leaves a permanent NULL result | Medium | Confirmed (code) | S |
| CLU-02 | During a rolling upgrade, old replicas rewrite shared JSON documents and drop newer fields cluster-wide | Medium | High confidence | M |
| SEC-11 | Race in the concurrent-session registry lets the per-user session limit be exceeded | Low | Confirmed / High | S |
| (Low and Informational) | 40 further items in the tables below | | | |

---

## High findings (full format)

### ENT-01: Binary attributes are written back as base64 text, corrupting data

1. **ID:** ENT-01
2. **Title:** Binary attributes read as base64 are written back as base64 *text*, corrupting jpegPhoto, userCertificate and similar values (including LDIF import)
3. **Category:** Functional correctness / data integrity
4. **Severity:** High. The impact is data corruption, which is Critical-class. It only occurs where an administrator has put a binary attribute on a form, and none of the shipped seed forms do, so it is rated High.
5. **Confidence:** Confirmed at runtime.
6. **Location:**
   - `ldap/LdapDirectory.java:73-74` (`BINARY_ATTRIBUTES`), `:477-489` (`add`), `:491-519` (`modify`, `modifyValues`), `:596-608` (`toEntry`).
   - `service/EntryService.java:653-658` (create builds `List<String>` values), `:774-780` (`REPLACE` with `String[]`).
   - `transfer/EntryTransfer.java:316-319` (LDIF import re-encodes bytes as base64).
7. **Component:** `LdapDirectory.toEntry/add/modify`, `EntryService.create/doUpdate`, `EntryTransfer.parseLdif`.
8. **Description:**
   - On read, `toEntry` base64-encodes the values of attributes in `BINARY_ATTRIBUTES`. The API and UI therefore show a base64 string.
   - On write, the same strings are passed to `new Attribute(name, List<String>)` and `new Modification(REPLACE, attr, String[])` with no decoding, so the directory stores the ASCII bytes of the base64 text.
   - LDIF import reads raw bytes (`jpegPhoto::`), base64-encodes them into the row, and then writes that text.
   - The binary list is also incomplete: `userSMIMECertificate`, `userPKCS12`, `cACertificate` and `audio` are decoded as UTF-8 on read, which loses data.
9. **Root cause:** An asymmetric codec. Binary detection and encoding exist on the read path, but the write paths never decode.
10. **Reproduce (performed):**
    1. As admin, add field `jpegPhoto` (widget `text`) to form `form-partner`.
    2. `POST /api/directories/def-partners/import?format=ldif&mode=create` with an entry containing `jpegPhoto:: /9j/4AAQSkZJRgABAg==` (JPEG magic bytes).
    3. `GET /api/directories/def-partners/entry?dn=...` returns `jpegPhoto: ["LzlqLzRBQVFTa1pKUmdBQkFnPT0="]`. That decodes to the ASCII text `/9j/4AAQSkZJRgABAg==`, not the JPEG bytes.
11. **Execution path:**
    - `TransferController.importEntries`, then `EntryTransfer.parse` (base64-encode), then `EntryTransfer.run`, then `EntryService.create`, then `LdapDirectory.add` (no decode).
    - Edit form: `DirectoryController` PUT, then `EntryService.update`, then `doUpdate`, then `LdapDirectory.modify`.
12. **Impact:**
    - Photos and certificates are silently corrupted.
    - On OpenLDAP, `userCertificate;binary` writes are rejected (LDAP result 21, so HTTP 400). Elsewhere, certificate-based sign-in mappings that compare certificate bytes stop matching.
    - An LDIF export-then-import round trip corrupts every changed binary value.
13. **Under load:** Not load-dependent; every write of a binary field is affected.
14. **Code excerpt:**
    ```java
    // LdapDirectory.toEntry (read)
    if (BINARY_ATTRIBUTES.contains(name) || BINARY_ATTRIBUTES.contains(a.getBaseName().toLowerCase())) {
      for (byte[] b : a.getValueByteArrays()) values.add(Base64.getEncoder().encodeToString(b));
    // LdapDirectory.add (write): no decode
    attributes.forEach((k, v) -> { if (!v.isEmpty()) attrs.add(new Attribute(k, v)); });
    ```
15. **Remediation:**
    - Introduce one codec, `LdapDirectory.attribute(name, List<String>)`, that base64-decodes values when `isBinary(name)` and builds the attribute from `byte[][]`. Use it in `add`, `modify`, `modifyValues` and `EntryService` diffs.
    - Return 400 on invalid base64.
    - Detect binary attributes from the schema syntax (OIDs `1.3.6.1.4.1.1466.115.121.1.5`, `.8`, `.9`, `.10`, `.28`, `.40`) in addition to the static list.
16. **Proposed change:**
    ```java
    static Attribute toAttribute(String name, List<String> values) {
      if (!isBinary(name)) return new Attribute(name, values);
      byte[][] raw = values.stream().map(v -> {
        try { return Base64.getDecoder().decode(v); }
        catch (IllegalArgumentException e) { throw ApiException.badRequest("\"" + name + "\" must be base64"); }
      }).toArray(byte[][]::new);
      return new Attribute(name, raw);
    }
    // add(): attrs.add(toAttribute(k, v)); doUpdate(): new Modification(type, attr, toAttribute(attr, next).getValueByteArrays())
    ```
    Also make `sameSet` compare decoded bytes for binary attributes.
17. **Effort:** M.
18. **Regression risk:** Medium. Every write path must be covered, and existing binary values that were already corrupted cannot be repaired automatically.
19. **Validation:**
    - New test `EntryChangesTest.binaryAttributeRoundTripsByteForByte`: create, update and LDIF-import an entry with `jpegPhoto` bytes `FF D8 FF E0 ...`; read the raw entry with the SDK and assert `Arrays.equals`.
    - LDIF export, then import, then byte-compare.
20. **Evidence:** Runtime reproduction above (`scratchpad bench/ent01b.py`, recorded in AUDIT_COVERAGE). Code excerpts as quoted. Reviewer trace ENT-01.

### FE-01: Modal focus jumps to the first field on every parent re-render

1. **ID:** FE-01
2. **Title:** The shared `Modal` re-runs its focus effect on every parent render, so typed text is split across fields and wrong values are submitted
3. **Category:** Frontend functional correctness / accessibility
4. **Severity:** High. Values are silently split across fields; a bulk member change can add a bogus member or remove the wrong one.
5. **Confidence:** Confirmed by a component test with the real components (Vitest + user-event).
6. **Location:** `web/src/components/ui.tsx:166-182` (effect dependencies `[open, onClose, dismissible]`). Callers that pass a fresh `close` function on every render:
   - `MembersCard.tsx:49-52, 75-113`
   - `groups/GroupParts.tsx` (DecisionDialog 179-191, RequestAccessDialog 111-131)
   - `ImportDialog.tsx:101-115`
   - `GroupPage.tsx:504-528` (MemberEndDateDialog)
   - Intermittently, `DashboardEditorPage.tsx:186-189` and `ExplorerPage.tsx:154`, which re-render on job polls.
7. **Component:** `Modal` (ui.tsx).
8. **Description:** Each keystroke updates parent state, which creates a new `onClose` function. The effect's cleanup restores focus to the trigger, and the next run focuses the first field again after `setTimeout(0)`.
9. **Root cause:** An unstable callback is listed as an effect dependency in a component that performs imperative focus management.
10. **Reproduce:**
    1. Open a group, click "Change members in bulk", click the "Remove" textarea and type `abc`. Result: Remove = `a`, Add = `bc`, focus is in Add.
    2. In an access-request decision dialog, type the note `ok then`. Result: note = `o`, focus is on the date input.
11. **Execution path:** keypress, `setState` in parent, new `close`, effect cleanup and re-run, `focus()` on the first field. "Apply" then sends the wrong add and remove lists through `useChangeMembers`, which calls `POST /api/groups/.../members`.
12. **Impact:** Wrong group membership changes; truncated approval notes; possibly a changed end date. Keyboard and screen-reader users are disoriented.
13. **Under load:** Not load-dependent. Worse while background polling re-renders parents.
14. **Code excerpt:**
    ```tsx
    useEffect(() => {
      if (!open) return;
      const prev = document.activeElement as HTMLElement | null;
      ...
      const t = setTimeout(() => { ref.current?.querySelector<HTMLElement>('input, select, textarea, button:not(.modal-close)')?.focus(); }, 0);
      return () => { clearTimeout(t); document.removeEventListener('keydown', onKey); prev?.focus?.(); };
    }, [open, onClose, dismissible]);
    ```
15. **Remediation:** Keep the latest `onClose` and `dismissible` in refs, and make the effect depend only on `open`.
16. **Proposed change:**
    ```tsx
    const onCloseRef = useRef(onClose); const disRef = useRef(dismissible);
    useLayoutEffect(() => { onCloseRef.current = onClose; disRef.current = dismissible; });
    useEffect(() => {
      if (!open) return;
      const prev = document.activeElement as HTMLElement | null;
      const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape' && disRef.current) onCloseRef.current(); };
      document.addEventListener('keydown', onKey);
      const t = setTimeout(() => ref.current?.querySelector<HTMLElement>('input, select, textarea, button:not(.modal-close)')?.focus(), 0);
      return () => { clearTimeout(t); document.removeEventListener('keydown', onKey); prev?.focus?.(); };
    }, [open]);
    ```
17. **Effort:** S.
18. **Regression risk:** Low.
19. **Validation:** Add tests to `web/src/components/*.test.tsx`. For each dialog, type into a field other than the first, then assert that field's value and `document.activeElement`. The scratch tests used in the audit fail today and are listed in TESTING_AND_BENCHMARK_PLAN.
20. **Evidence:** Vitest output: `activeElement id: _r_0_-add remove value: "a" add value: "bc"`; `note value: "o" active: INPUT date`.

### ENT-04: The entry-expiry run ignores truncation, and one failure aborts it

1. **ID:** ENT-04
2. **Title:** Sponsor expiry notifications are silently skipped for entries beyond the search size limit; one failing entry aborts the whole run
3. **Category:** Functional correctness / reliability
4. **Severity:** High. Sponsors are not told that accounts are about to expire, which is a governance and lifecycle failure.
5. **Confidence:** Confirmed by code; not reproduced at runtime.
6. **Location:** `expiry/EntryExpiryService.java:100-126` (`run`), `:177-196` (`sponsored`), and `notify()`.
7. **Component:** `EntryExpiryService.run/sponsored/notify`.
8. **Description:**
   - `run()` reads every entry that has the date attribute through `searchInNamespace(def, null, presence(dateAttr), SCAN_LIMIT=5000, ...)` and discards `truncated()`.
   - The search is not paged, so AD's MaxPageSize (1000) and OpenLDAP's default `sizelimit` (500) cut it far below 5000.
   - The date window is applied on the client after the size cut, so which entries are kept is arbitrary.
   - `notify()` has no per-entry try/catch: one audit, webhook or SMTP failure aborts the run until the next day.
9. **Root cause:** A non-paged, client-filtered scan with truncation ignored, and no per-item failure isolation.
10. **Reproduce:**
    1. Configure an expiry definition on a directory with a server size limit of 100.
    2. Create 250 entries whose dates fall inside the warning window.
    3. Run expiry. Only some of the entries produce notifications, and no warning is logged.
11. **Execution path:** Scheduled `EntryExpiryService.run` (single scheduler thread, see JOB-07), then `EntryService.searchInNamespace`, then `LdapDirectory.search` (sizeLimit 5000, not paged), then a filter on `Dates.parse`, then `notify`.
12. **Impact:** Missed expiry warnings and sponsor emails, so accounts lapse without review, or stay active without the expected renewal workflow.
13. **Under load:** Gets worse as the directory grows. Above the server size limit the coverage becomes partial and arbitrary.
14. **Code excerpt:**
    ```java
    found = entries.searchInNamespace(def, null, Filter.createPresenceFilter(x.dateAttribute()), SCAN_LIMIT,
        List.of(def.titleAttribute(), x.dateAttribute(), x.sponsorAttribute())).entries();
    ...
    notified++;
    if (notify(def, e, end, left)) mailed++;
    ```
15. **Remediation:**
    - Use the paged `DataSources.scan`, or `LdapDirectory.scan`, with a server-side date window `(&(attr>=today)(attr<=today+warn))`. GeneralizedTime compares lexically for UTC values.
    - Log and alert when results are truncated.
    - Wrap each `notify` in try/catch.
    - Memoize sponsor mail lookups.
16. **Proposed change:** Replace the search with `ldap.scan(def.baseDn(), scope, and(presence, ge, le), attrs, e -> { try { ... } catch (RuntimeException ex) { log.warn(...); failures++; } })`. Return `failures` in `Run`.
17. **Effort:** M.
18. **Regression risk:** Low–Medium. The date window must handle both formats (GeneralizedTime and ISO) that `Dates` supports.
19. **Validation:** Integration test with an InMemoryDirectoryServer configured with `setSizeLimit(100)` and 250 dated entries; all 250 must be notified. A second test where one sponsor lookup throws must still notify the others.
20. **Evidence:** Code excerpt; reviewer trace ENT-04, re-checked by the lead.

### ENT-08: Entry list cannot reach entries past 1000, and sorting covers an arbitrary subset

1. **ID:** ENT-08 (functional side; the performance side is in PERFORMANCE_REPORT)
2. **Title:** The directory list reads at most 1000 entries per request, then sorts and pages them in memory: nothing past 1000 matches is reachable, and "sorted" pages are not globally sorted
3. **Category:** Functional correctness + performance
4. **Severity:** High. The core browsing function is wrong for directories with more than 1000 matching entries. The UI shows a warning, but the ordering it shows is still misleading.
5. **Confidence:** Confirmed by measurement.
6. **Location:** `service/EntryService.java:67` (`LIST_LIMIT = 1000`), `:381-404` (`list`); `web/src/pages/DirectoryPage.tsx:191` (warning).
7. **Component:** `EntryService.list`.
8. **Description:** Every page request runs the LDAP search with sizeLimit 1000, sorts the returned entries by the chosen attribute, and returns `subList(page)`. With more than 1000 matches, the server returns an arbitrary 1000 (usually in its internal order), so "sort by name" sorts only that subset. Pages beyond 1000/pageSize are empty.
9. **Root cause:** In-memory sort and paging over a size-limited search, with no server-side sort or paging (SSS/VLV or a paged cookie).
10. **Reproduce (performed):**
    1. Import 20,000 entries into `def-staff`.
    2. `GET /api/directories/def-staff/entries?page=1&pageSize=50` returns `total: 1000, truncated: true`; pages 21 and later are empty.
    3. Sorting by `sn` ascending does not start at the alphabetically first surname in the directory.
11. **Execution path:** `DirectoryPage` (react-query, key includes page, sort and q), then `GET /api/directories/{id}/entries`, then `EntryService.list`, then `LdapDirectory.search`.
12. **Impact:** Users cannot find entries by browsing or sorting, and "first/last by name" is wrong. The performance side (40× read amplification, p50 1.25 s at 32 users) is in PERFORMANCE_REPORT.
13. **Under load:** Each page click re-reads 1000 entries. Measured: 32 concurrent users gave 25.3 req/s with p99 2.0 s.
14. **Code excerpt:** see ARCHITECTURE_REVIEW §6.2 and:
    ```java
    LdapDirectory.Result result = ldap(def).search(def.baseDn(), scope(def.scope()), filter, LIST_LIMIT, new ArrayList<>(attrs));
    ... .sorted(cmp).toList();
    return new EntryListResponse(sorted.subList(from, to), sorted.size(), page, pageSize, result.truncated());
    ```
15. **Remediation:**
    - Short term: a per-session cache of sorted DNs keyed by (definition, q, sort, config version) with a 30–60 s TTL, so paging does not re-read. Enforce a minimum of 2–3 characters per search term.
    - Long term: use the Server-Side Sort (RFC 2891) and VLV (draft-ietf-ldapext-ldapv3-vlv) controls when the root DSE advertises them (AD, OpenLDAP with `sssvlv`, 389-DS). Otherwise use a simple-paged cookie per session for unsorted browsing, and report "more than N" honestly.
16. **Proposed change:** `EntryService.list`: when `supportedControl` contains `1.2.840.113556.1.4.473` and `2.16.840.1.113730.3.4.9`, add `ServerSideSortRequestControl(sortKey)` and `VirtualListViewRequestControl(offset=from+1, before=0, after=pageSize-1, contentCount=0)`, and return `targetPosition` and `contentCount` as the total.
17. **Effort:** L (S for the cache and minimum query length).
18. **Regression risk:** Medium. Server-specific control support needs a fallback, and sorting semantics differ from Java's `compareTo`.
19. **Validation:**
    - Test with InMemoryDirectoryServer, which supports SSS and VLV: 3000 entries, sorted by `sn`, page 50 returns the globally correct slice.
    - Benchmark per TESTING_AND_BENCHMARK_PLAN B-1.
20. **Evidence:** Measured results in PERFORMANCE_REPORT §Measurements; code excerpt above.

### LIC-01: A forward clock jump permanently moves license evaluation forward

1. **ID:** LIC-01
2. **Title:** The "latest time seen" anti-rollback value only moves forward, has no upper bound and uses the replica's wall clock, so one forward jump (NTP fault, VM restore, manual mistake) makes the license EXPIRED or READ_ONLY cluster-wide until the stored value is edited by hand
3. **Category:** Functional correctness / availability
4. **Severity:** High. The whole application can become read-only.
5. **Confidence:** High confidence (code is conclusive; not reproduced, because changing the container clock was not done).
6. **Location:**
   - `com/enssolutions/license/LicenseManager.java:360-383` (`now()`)
   - `com/enssolutions/license/JdbcLicenseStore.java:271-292` (`raiseLatestTimeSeen`)
   - `com/enssolutions/license/FileLicenseStore.java:185-203` (same ratchet)
7. **Component:** `LicenseManager.now()`, `LicenseStore.raiseLatestTimeSeen`.
8. **Description:**
   - Every `LATEST_TIME_INTERVAL`, the replica writes `max(stored, its own wall clock)`.
   - If any replica's clock is ahead by more than `CLOCK_TOLERANCE` (1 day), every replica afterwards sets `clockSetBack` and evaluates licenses as of `latestSeen − 1 day`.
   - A subscription close to its end date is then evaluated as past it (GRACE, then EXPIRED, with READ_ONLY enforcement) even after the clock is fixed.
   - The only signal is an hourly WARN log line.
9. **Root cause:** The anti-tamper guard trusts any single replica's forward time with no plausibility bound, and offers no administrative reset.
10. **Reproduce (test environment only):**
    1. Shared DB mode, two replicas.
    2. On replica A run `date -s '+2 years'` and call `GET /api/license`.
    3. Restore the clock. `GET /api/license` on either replica still reports the evaluation as of +2 years − 1 day.
11. **Execution path:** `LicenseInterceptor` on each `/api` request, then `LicenseManager.current()`, then `now()`, then `raiseLatestTimeSeen`.
12. **Impact:** Application-wide READ_ONLY (writes refused) or an unlicensed state, and recovery needs a manual DB or file edit.
13. **Under load:** Not load-dependent; affects every replica.
14. **Code excerpt:**
    ```java
    latestSeen = store.raiseLatestTimeSeen(wall).orElse(null);
    ...
    clockSetBack = latestSeen != null && wall.isBefore(latestSeen.minus(CLOCK_TOLERANCE));
    return clockSetBack ? latestSeen.minus(CLOCK_TOLERANCE) : wall;
    // JdbcLicenseStore: UPDATE ... SET latest_seen_ms = ? WHERE product = ? AND (latest_seen_ms IS NULL OR latest_seen_ms < ?)
    ```
15. **Remediation:**
    1. In JDBC mode, use the database clock: `SET latest_seen_ms = GREATEST(COALESCE(latest_seen_ms,0), (EXTRACT(EPOCH FROM clock_timestamp())*1000)::bigint)`.
    2. Bound each raise by the monotonic time elapsed since the last observation plus a margin (for example 1 h).
    3. Add an audited administrative reset, a `license_clock_behind` gauge and a UI banner.
16. **Proposed change:** As in item 15. The library change belongs in `com.enssolutions.license`; that is a vendor-owned package, so coordinate with its owner.
17. **Effort:** M.
18. **Regression risk:** Medium (security-relevant anti-rollback logic).
19. **Validation:** Unit test with a `Clock` that jumps forward 2 years and back: with the bound in place, evaluation returns to wall time after the correction. Test that the admin reset is audited.
20. **Evidence:** Code excerpts; reviewer trace LIC-01, re-checked by the lead.

---

## Medium findings (condensed)

Each entry covers location, root cause, reproduction, impact, fix, effort and risk, and the regression test.

**ENT-11 – Lost updates on concurrent edits** (High confidence)
- **Location:** `service/EntryService.java:690-830` (`doUpdate`).
- **Root cause:** The entry is read, diffed against the form, and written with `REPLACE` of whole multi-valued attributes from that earlier read. The namespace and filter checks are separate operations, not atomic with the write.
- **Reproduce:** Two editors open the same entry; A changes `telephoneNumber`, B changes `mail`; the second save reverts the first editor's other changes to multi-valued fields.
- **Fix:**
  - Send an RFC 4528 `AssertionRequestControl` (`(&<definition filter>(modifyTimestamp=<read value>))`, or `entryCSN` on OpenLDAP).
  - Map result 122 to HTTP 409.
  - Expose an `ETag` and accept `If-Match`.
- **Effort / risk:** M / Medium.
- **Test:** Two interleaved updates; the second gets 409.

**ENT-12 – Config file can be lost on crash** (High confidence; same root cause as CLU-07)
- **Location:** `store/ConfigStore.java:237-250`.
- **Root cause:** Temp file write plus `ATOMIC_MOVE`, with no `FileChannel.force` and no directory fsync. On XFS or overlayfs, a crash after the rename can leave a zero-length file; `loadFile` then throws and the application will not start.
- **Fix:** `force(true)` on the temp file, fsync the directory after the move, keep `portal-config.json.bak`, and fall back to it when parsing fails.
- **Effort / risk:** S / Low.
- **Test:** Truncate the file to 0 bytes; startup recovers from `.bak` and logs a WARN.

**MET-07 – Histogram overflow fails the whole dashboard** (Confirmed by code)
- **Location:** `metrics/Aggregator.java:383-391`.
- **Root cause:** With max = 9.22e18 (AD `accountExpires` "never") and min = 0, `(long)(max-min)` saturates to `Long.MAX_VALUE`, and `+1` overflows to `Long.MIN_VALUE`. The small-range branch then allocates `new long[0]` and throws `ArrayIndexOutOfBoundsException`. `finish()` and `relabel()` run outside the per-widget try (`MetricEngine.java:134-153`), and that catch covers only `DirectoryException|ApiException`, so the whole job fails. A `StackOverflowError` from a regex also escapes.
- **Fix:** `double span = max - min + 1; if (integers && span >= 1 && span <= limit) {...}`. Wrap per-widget finish and relabel in `catch (RuntimeException | StackOverflowError e)`.
- **Effort / risk:** S / Low.
- **Test:** Numeric widget over the values {0, 9223372036854775807}; the dashboard returns a histogram, and an error in one widget does not fail the others.

**MET-12 – AD ranged values undercounted** (High confidence)
- **Location:** `service/DataSources.java:140-165`, `service/EntryValues.java:20-31`.
- **Root cause:** Scans do not follow AD's `member;range=0-1499` retrieval (`withAllValues` exists but is unused here), so `valueCount` and distributions stop at 1500 with no warning. Completeness only needs presence, yet downloads every value.
- **Fix:** Detect `;range=` and either fetch the remaining ranges or flag the result as approximate. Answer completeness with `(attr=*)` count searches using the `1.1` attribute list.
- **Effort / risk:** M / Low–Medium.
- **Test:** Embedded directory with ranged-retrieval emulation, or an AD lab with a group of more than 1500 members.

**FE-02 – Job polling never stops after a 404** (Confirmed by trace)
- **Location:** `web/src/api/hooks.ts:553-561` (`useJob`), `:543-551` (`useJobs`).
- **Root cause:** `refetchInterval: q => q.state.data && !jobActive(q.state.data) ? false : 1000`. On a 404 (job expired, server restart, other replica) there is no data, so polling continues once a second forever, even in hidden tabs (`refetchIntervalInBackground: true`).
- **Impact:** 86,400 requests a day per stale tab, a stuck "computing" UI, and log noise.
- **Fix:** Return `false` when `q.state.status === 'error'` (or after `fetchFailureCount >= 3`). For `useJobs`, poll in the background only while a job is active. In `useBackgroundQuery`, restart the parent query on a 404.
- **Effort / risk:** S / Low.
- **Test:** Fake timers plus a mocked 404; the fetch count stops increasing.

**FE-03 – ImportDialog during an import** (High confidence)
- **Location:** `web/src/components/ImportDialog.tsx:96-161`.
- **Root cause:** While the import is pending, "Check file", the file and format inputs, Cancel, Escape and the backdrop all remain active. Any of them calls `mutate()` or `reset()`, which detaches `onSuccess: setDone`, so the summary is lost. "Check file" re-enables Import, which allows a duplicate import. `readText` rejections are unhandled.
- **Fix:** `const busy = run.isPending`; `<Modal dismissible={!busy}>`; `disabled={busy}` on all controls; a sequence ref and try/catch around the file read.
- **Effort / risk:** S / Low.
- **Test:** With a pending mutation, the controls are disabled and the summary renders on resolve.

**FE-04 – Validation regex dialect mismatch** (Confirmed by the reviewer, Node vs Java)
- **Location:** `shared/src/validation.ts:92-98`, `shared/src/schema.ts:141-147`; server `service/FormValidator.java:92-99`.
- **Root cause:** Patterns are evaluated with JavaScript `RegExp` (no `u` flag) in the browser and Java `Pattern` on the server:

  | Pattern | Input | Browser | Server |
  |---|---|---|---|
  | `\p{L}+` | `José` | rejected | accepted |
  | `\p{Alpha}+` | any letters | rejected | accepted |
  | `(?i)…`, `\d++` | any | SyntaxError, shown as "invalid validation pattern" | valid |

  `\s` also differs (NBSP).
- **Fix:** Compile with the `u` flag and skip the client check when the pattern does not compile in JavaScript (the server still validates). Add server-side lint at form save that rejects patterns that do not compile in both engines.
- **Effort / risk:** M / Medium.
- **Test:** One shared fixture of pattern and value pairs run in Vitest and JUnit, asserting identical verdicts.

**FE-05 – Stale search result picked on Enter** (High confidence)
- **Location:** `web/src/components/DirectorySearchSelect.tsx:40-81`; `useOptionSearch` uses `placeholderData: prev`.
- **Root cause:** During the 250 ms debounce and while the fetch is in flight, `results` still belong to the previous query, and Enter selects `results[0]`.
- **Impact:** The wrong DN is stored in manager, member or owner fields.
- **Fix:** `const current = q === query.trim() && !search.isPlaceholderData && !search.isFetching;` ignore Enter while `!current`.
- **Effort / risk:** S / Low.
- **Test:** With a deferred fetch, press Enter early; nothing is picked.

**GRP-04 – Governed request submitted before local checks** (Confirmed by code)
- **Location:** `groups/GroupService.java:978-1001`; `AccessRequests.java:143-158`.
- **Root cause:** `governance.submit` runs before `requests.add`, which holds the 409 duplicate check and the 25-pending cap. A double click, retry or at-cap request creates console requests that are never recorded locally.
- **Fix:** Reserve locally first, attach the console id, remove the reservation on failure; send an idempotency key; rate-limit.
- **Effort / risk:** M / Medium.

**GRP-05 – Governed requests stuck pending** (Confirmed by code)
- **Location:** `GroupService.java:255-279, 1027-1033, 1323`.
- **Root cause:** Governed requests are refreshed only from `requests("mine")`. A console 404 or unknown state leaves them pending forever; they count toward the cap and block asking again.
- **Fix:** Close on 404 or a terminal state; add a ShedLock'd refresh job; add an expiry fallback.
- **Effort / risk:** M / Low.

**GRP-06 – End dates dropped on any 404** (High confidence)
- **Location:** `GroupService.java:1254-1256, 1269-1271`.
- **Root cause:** `readInNamespace` also returns 404 when a group stops matching a changed filter or form objectClass, after a baseDn change, or on a transient miss. The job then removes every end date for the group, with no audit event.
- **Fix:** Drop records only when `ldap.get(groupDn)` confirms the group is gone; otherwise warn and keep them. Audit every drop.
- **Effort / risk:** S / Low.

**GRP-07 – End dates not updated by other member-change paths** (Confirmed by code)
- **Location:** `MembershipExpiries` is only touched from `groups/`.
- **Root cause:** The entry editor, bulk tool (`TransferController.java:115`), integration API (`IntegrationApi.java:221`) and renames never clear or move records. A member who is removed and re-added keeps the stale end date and is removed later; a renamed member never expires.
- **Fix:** Listen for `EntryChanged` (or hook `Memberships.change`) to clear records for removed values; track `entryUUID`.
- **Effort / risk:** M / Medium.

**GRP-08 – Rollback removes the end date after a successful LDAP change** (High confidence)
- **Location:** `GroupService.java:645-655, 1187-1193`.
- **Root cause:** After an LDAP response timeout on a modify that actually completed, or an audit failure after `modifyValues`, the member stays in the group with no end date, and `decide()` reopens the request.
- **Fix:** Roll back only values verified to be absent.
- **Effort / risk:** S / Low.

**GRP-09 – Owners cannot see requests beyond the truncation limits** (Confirmed by code)
- **Location:** `GroupService.java:92, 332-336, 1066-1078, 808-813`.
- **Root cause:** Owner and container filters take only the first 50 user groups, and `canDecide` uses a 1000-DN scan, while `managed()` checks all of them, so the views disagree.
- **Fix:** A per-request base-scope ownership check cached per Reviewer; chunked OR filters.
- **Effort / risk:** M / Low.

**AUD-10 – False "Broken" audit chain report** (Confirmed by code)
- **Location:** `audit/AuditStore.java:150-223` (`headSeq()` read at 216, after the scan); `web/AdminAuditController.java:166-186` records `audit.verified` with ALERT severity, which is forwarded.
- **Root cause:** An append between the scan and the head read produces "chain ends at X, head X+1".
- **Fix:** Snapshot the head first and verify up to it.
- **Effort / risk:** S / Low.
- **Test:** Append concurrently during `verify()`; the result is intact.

**AUD-11 – Retention halts at a non-prunable event** (Confirmed by code)
- **Location:** `audit/AuditLifecycle.java:104-110`; `FileAuditStore.java:298-306, 593-600`; `JdbcAuditStore.java:220-233`.
- **Root cause:** Pruning stops at the first event that is not both delivered and older than the cutoff. A single future-dated event (clock jump) or a dead forwarder blocks pruning silently. `monthFor()` never goes below the head month, so later events go into a far-future month file that grows without limit.
- **Fix:** Clamp the write month to now + 1; allow pruning past a future-dated event; add an `audit.retention-blocked` alert.
- **Effort / risk:** S–M / Low.

**AUD-07 – Forwarder restart race** (High confidence)
- **Location:** `audit/AuditForwarder.java:72-118`; `AuditDelivery.java:291-298`.
- **Root cause:** One `running` flag is shared across thread generations. A thread that outlives `join(5 s)` (blocked in Splunk's 10 s read, or in AUD-05) resumes after the next `start()`, giving two loops and a cursor that can move backwards.
- **Fix:** A `volatile Thread` field; the loop runs `while (running && thread == self)`; the cursor only moves forward.
- **Effort / risk:** S / Low.

**JOB-03 – Cancel does not cancel queued work** (High confidence)
- **Location:** `jobs/JobService.java:85-92, 179, 309-357`; `Job.java:183-192`.
- **Root cause:** `future.cancel()` is never called and the executor queue is unbounded. Looping "import (queued), then cancel" pins one parsed import payload (up to `IMPORT_MAX_BYTES`) per job.
- **Fix:** `f.cancel(false)` for queued jobs; a bounded `ThreadPoolExecutor` that returns 429 when full.
- **Effort / risk:** S / Low.

**JOB-05 – `JobMirror.published` leak** (Confirmed by code)
- **Location:** `JobService.java:223-228` (cap eviction is `jobs.remove(j.id)`, with no `mirror.forget`); `JobMirror.java:36, 73, 79-81`.
- **Fix:** Call `mirror.forget(j.id)` on cap eviction too.
- **Effort / risk:** S / Low.

**JOB-06 – Permanent NULL job result after one failed write** (Confirmed by code)
- **Location:** `JobMirror.java:56-76`.
- **Root cause:** `resultPublished` is set before the DB write.
- **Fix:** Set it after the update succeeds.
- **Effort / risk:** S / Low.

**CLU-02 – Rolling upgrade drops new fields** (High confidence)
- **Location:** `store/ConfigStore.java:126-140, 214-235`; `cluster/SharedJsonList.java:99-110`.
- **Root cause:** `fail-on-unknown-properties: false`, and writers rewrite whole documents. An admin edit on an old pod during a rollout drops fields that only the newer version knows (for example, expiry and group-access settings), cluster-wide.
- **Fix:** Refuse to write a document whose stored `version` is newer than the code's, or preserve unknown fields (`@JsonAnySetter`).
- **Effort / risk:** M / Medium.

---

## Low and Informational findings

| ID | Sev | Conf | Title | Location | Fix (effort) |
|---|---|---|---|---|---|
| ENT-15 | Low | Confirmed | Default-locale case conversion: under a Turkish locale `AccessLevel.parse("write")` throws, so users with WRITE grants get 500; `objectGUID` misses binary detection | `model/AccessLevel.java:23-25`; `ldap/LdapDirectory.java:590-607`; `EntryService.java:388` | Use `Locale.ROOT` everywhere and add an ArchUnit rule; run tests with `-Duser.language=tr` (S) |
| ENT-16 | Low | Confirmed | A permission grant posted with the definition *slug* is stored under the slug and never applies | `web/AdminPermissionsController.java:74-88` | Store `def.id()` (S) |
| ENT-18 | Low | Confirmed | Drop-down lookup size limit `2n+10` rejects valid values when many entries share a value (for example a department) | `service/DirectoryOptions.java:215-227` | Loop per value or use sizeLimit 1 per value (S) |
| ENT-20 | Low | High | Schema import unfolds LDIF continuation lines by inserting a space, corrupting folded values | `ldap/SchemaMapper.java:229-233` | Unfold `\r?\n ` to `""` per RFC 2849 (S) |
| ENT-21 | Low | Confirmed | Import edge cases: `getAttributeValues()[0]` on multi-valued RDNs; a `"` mid-cell toggles quoting; a lone CR is dropped; a trailing comma is an error; `cn;lang-fr` overwrites `cn` | `transfer/EntryTransfer.java:371-377, 310-320`; `transfer/Csv.java:103-167` | RDN value by attribute name; strict RFC 4180; ignore LDIF attributes with options (S) |
| ENT-22 | Low | Confirmed | Dates ignore timezone offsets (off by one day); `20261231garbage` passes; renew writes an ISO date into a GeneralizedTime attribute (rejected) | `service/Dates.java:192-210` | `StaticUtils.decodeGeneralizedTime` + UTC; format from schema syntax (S) |
| ENT-23 | Low | Confirmed | `changeValues` (bulk members, owner approvals, sponsor renewals, expiry job) skips the definition-filter check that `update` enforces | `service/EntryService.java:874-918` | Compute present − remove + add and check it (S) |
| GRP-15 | Low | High | Two owners removing each other at the same time leaves the group with no owner | `GroupService.java:680-690` | Re-check after modify or use an assertion control (S) |
| GRP-16 | Low | Confirmed | Approving a stale request overwrites the member's existing end date | `GroupService.java:1185-1189, 638-647` | Skip the end-date change if the requester is already a member (S) |
| GRP-17 | Low | Confirmed | `members()` page arithmetic overflows on a huge `page` parameter, giving 500 | `GroupService.java:570-572` | Compute the offset as `long` and clamp (S) |
| GRP-23 | Low | Confirmed | Expiry job: one bad record aborts the whole run; a missing member field is skipped silently | `GroupService.java:1259-1310` | try/catch per group and record (S) |
| GRP-25 | Low | Confirmed | Requests for groups deleted or renamed outside `deleteGroup` stay pending; approving returns 404 and reopens the request | `GroupService.java:935-958, 1185-1193` | Sweep that closes requests whose group is gone (S) |
| AUD-17 | Low | Potential | A UDP syslog message over 65,507 bytes throws every time; the batch is retried forever and retention halts | `audit/SyslogForwarder.java:110-118` | Truncate with a marker, or skip and audit (S) |
| AUD-20 | Low | Confirmed | JDBC `afterCommit` emit runs outside the lock, so stdout and file outputs can be out of sequence order | `audit/JdbcAuditStore.java:141-167` | Ordered emitter (S) |
| HOOK-03 | Low | High | Webhook lease and due times use the replica's clock; `record()` does not check row ownership | `webhooks/JdbcDeliveries.java:59-82` | SQL `now()`; `WHERE status='pending' AND attempts=?` (S) |
| HOOK-04 | Low | High | An exception escaping `attempt()` aborts the run and skips the max-attempts check | `webhooks/WebhookService.java:528-541, 545-602` | Per-delivery try/catch (S) |
| CLU-06 | Low | High | `SharedDocuments.delete()` skips the advisory lock, so a concurrent `put` can resurrect a deleted result | `cluster/SharedDocuments.java:58-85` | Lock in delete (S) |
| ANA-09 | Low | High | Two saves of the same analysis share one temp file and can corrupt the stored result | `analysis/AnalysisResultStore.java:78-90` | `Files.createTempFile` + per-analysis lock (S) |
| MET-13 | Low | Confirmed | Truncation warning shows the configured max-entries instead of the number actually read | `metrics/MetricEngine.java:143-146` | Use `scan.entries()` (S) |
| SEC-08 | Low | Confirmed | The catch-all error handler turns Spring 4xx errors (415, type mismatch) into 500 with an ERROR stack trace | `web/ApiErrorHandler.java:129-133` | Map `ErrorResponse` and `ResponseStatusException` statuses first (S) |
| SEC-11 | Low | Confirmed/High | Session-registry race (`computeIfAbsent` vs `unregister`; shared mode not flushed) lets the per-user session limit be exceeded | `service/SessionService.java:242-321` | `compute` with removal inside; flush before counting (S) |
| SEC-12 | Low | Potential | `AuthService.template()` substitutes placeholders one after another, so a substituted value containing `{{dn}}` is expanded again | `service/AuthService.java:49-59` | Single-pass regex replacement (S) |
| FE-06 | Low | High | `useBackgroundQuery` writes a job result under the new key after the key changes (wrong directory's numbers can stick) | `web/src/api/hooks.ts:599-627` | Ignore placeholder pending jobs; remember `{key, job}` (S) |
| FE-08 | Low | Confirmed | Raw-fetch downloads bypass the session-expiry and license handlers and buffer up to 100k audit events with `res.blob()` | `web/src/api/hooks.ts:523, 771, 897` | Shared error handler; navigation-based download (S) |
| FE-09 | Low | High | "Form not found" / "Definition not found" flashes right after creating one | `web/src/pages/admin/FormEditorPage.tsx:349-351`; `DefinitionEditorPage.tsx:52-55` | Seed the cache or await invalidation before navigating (S) |
| FE-10 | Low | High | URL-synced search inputs are not updated on URL change (Back, sidebar link) and later re-apply old filters | `web/src/pages/DirectoryPage.tsx:63-90`; `admin/AuditPage.tsx:275-303` | Sync state from the URL in an effect (S) |
| FE-12 | Low | Confirmed | DN helpers: `isDnUnder` ignores multi-valued RDN ordering; `#hex` values, quoted escapes and escaped spaces are mishandled; DnBrowser root check compares raw strings and can go above the root | `shared/src/dn.ts:54-62, 119-134, 144-147, 179-191`; `web/src/components/DnBrowser.tsx:28-52` | Fix the parser; add `shared/src/dn.test.ts` (S) |
| FE-13 | Low | High | Withdraw button has no pending or disabled state: a double click sends two cancels and errors are lost | `web/src/pages/GroupsPage.tsx:324-327` | `loading` / `disabled` like the other buttons (S) |
| FE-15 | Low | Confirmed | Any error shows "Group not found"; a page past the end shows "This directory is empty" | `web/src/pages/GroupPage.tsx:20-26`; `DirectoryPage.tsx:236-239` | Use `ErrorAlert` for non-404 errors; clamp the page (S) |
| INF-06 | Low | Confirmed | `A11yDemoServer` sets `portal.data-dir` to a temp dir, but `application.yml` `${DATA_DIR:./data}` wins, so demo and e2e runs write config and audit into `backend/data` in the working copy | `backend/src/test/java/com/winllc/dsp/A11yDemoServer.java:27` | Set the property via `SpringApplication.setDefaultProperties` precedence or a `DATA_DIR` system property (S) |
| INF-07 | Low | Confirmed | Per-entry audit events written by an import job lack source IP, requestId and session (the job thread loses request context); only `data.imported` carries the IP | `transfer/EntryTransfer.java` (run on the job thread) | Pass an audit context into the job (S) |
| FE-17 | Info | Confirmed | Unhandled promise rejections (clipboard, file read) | `web/src/pages/EntryPage.tsx:70`; `ImportDialog.tsx:153-161` | `.catch(toast.error)` (S) |
| INF-08 | Info | Confirmed | `data.imported` has outcome "success" and the job is "succeeded" even when 1,821 of 5,000 rows failed (counts are in the details only) | `transfer/EntryTransfer.java` | Outcome "partial" or a WARN severity when failed > 0 (S) |
| MET-17 | Info | Confirmed | `MetricEngine.clearCache()` is never called; config changes show stale metrics for up to 60 s | `metrics/MetricEngine.java:98, 275-278` | Include the config version in the key (S) |
| MET-18 | Info | Confirmed | Metric date buckets are always UTC | `metrics/ValueTransform.java:102-130` | Document, or make the zone configurable (S) |
| ANA-10 | Info | Confirmed | Analysis findings are capped in scan order, then sorted (the "top" findings are not the worst ones) | `analysis/AnalysisService.java:419, 516` | Bounded top-N heap (S) |
| HOOK-07 | Info | Confirmed | No per-webhook ordering and no retry jitter | `webhooks/WebhookService.java:583-601` | Document; add jitter (S) |
| AUD-22 | Info | Confirmed | Retention ignores pull-API consumers; there is no signal when `after` precedes the oldest retained event | `audit/AuditLifecycle.java:104-110`; `AuditEventsController.java:340-348` | `X-Audit-Oldest` header or 410 (S) |
| GRP-19 | Low | Potential | Governed submit sends a bare username as `on_behalf_of` (ambiguous across directories) | `GroupService.java:995` | Send a directory-scoped identity (S) |
| GRP-22 | Low | Confirmed | Bulk decide repeats the owner scan for each of up to 50 ids | `GroupService.java:1204-1217` | One Reviewer per `decideAll` (S) |

## Regression tests for confirmed bugs

TESTING_AND_BENCHMARK_PLAN §2 lists a reproducing test for every Confirmed finding above, with its target test class.
