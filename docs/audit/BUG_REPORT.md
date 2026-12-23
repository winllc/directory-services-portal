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

**Second pass (2026-12-22):** the audit was run again on revision `2d1cf59` (release `v0.0.15`), after all the batches below were merged. Its results are in the "Second pass" section of this document; several first-pass fixes were found incomplete (see REMEDIATION_PLAN.md, "First-pass items re-opened by the second pass").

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

## Second pass (2026-12-22, revision `2d1cf59`, release `v0.0.15`)

The sections above describe revision `5792c26` and the fixes made since. This section is the second audit pass over the merged code: functional correctness findings from all ten slices. Security findings are in SECURITY_REPORT.md, performance and resource findings in PERFORMANCE_REPORT.md, test-suite findings in TESTING_AND_BENCHMARK_PLAN.md, and frontend library and lifecycle findings in FRONTEND_PLUGIN_AUDIT.md. Finding identifiers start with `P2-`.

**Remediation status (2026-12-22, Batch P2-A, code commit `fe8d667`):** P2-GRP-03 is fixed. The findings below describe the code as audited. Details, deviations and what was not verified are in REMEDIATION_PLAN.md, "Batch P2-A"; each fixed finding carries a "Remediation" line.

**Batch P2-B (2026-12-23, code commit `0e47ca6`):** no finding of this report was in the batch (it fixed nine findings of PERFORMANCE_REPORT).

**Batch P2-C (2026-12-23, code commits `94442fd` and `11fbba6`):** no finding of this report was in the batch (it fixed six findings of SECURITY_REPORT). P2-GRP-05, filed there, is also a correctness fix: a time-limited membership no longer becomes permanent without a record when the member or a unit above the group is renamed.

**Batch P2-D (2026-12-23, code commit `82b3e05`):** fourteen findings of this report are fixed, each with regression tests that fail on the code before: P2-ENT-01 (a write is not re-sent blindly), P2-AUD-03 and P2-FEP-03 (a cut export is marked partial, in the file, the audit trail and the page), P2-JOB-04 and P2-JOB-06 (comparisons and the scan limit), P2-AUD-05, P2-AUD-06, P2-AUD-07, P2-AUD-09, P2-AUD-10 and P2-AUD-11 (audit delivery and the integrity check under failures), P2-JOB-03 (whose results the job cap removes), P2-JOB-07 and P2-CLU-07 (an analysis deleted while it runs).

**Batch P2-E (2026-12-23, code commits `7cdfada`, `6dfe9d8` and `3d871d8`):** eight findings of this report are fixed, each with regression tests that fail on the code before: P2-GRP-04 (a group list asks about every group), P2-FEP-01 (one editor per analysis and per dashboard), P2-FEP-02 (permissions and analysis pages without the form builder), P2-FEP-05 (add-grant offers only the chosen directory's people), P2-FEP-06 (save warnings are shown), P2-FEC-01 (emptied drop-down settings), P2-FEC-04 (hyphen after a class shorthand) and P2-FEC-05 (the chart editor keeps what is typed).

**Batch P2-F (2026-12-23, code commit `bf5dcdc` and `1925291`):** five findings of this report are fixed: P2-INF-06 (a build reports its release's version), P2-INF-09 (the chart installs with a list of directory addresses), P2-INF-10 (restart annotations describe the stored secret), P2-INF-12 (the native package's settings work, and its installer keeps a way back and fails when nginx refuses the site) and P2-INF-13 (a backup with the API stopped, owner-only archives, the license volume, and an upgrade that puts things back). One finding was added and fixed while verifying: **P2-INF-21**, a jar built with the Maven wrapper recorded 1980 as its build time, the date perpetual licenses' maintenance is checked against; whether any released image is affected is not established. The two package fixes are proven against the previous scripts with stand-ins (49 and 34 checks, of which 32 and 19 fail on the previous versions) and **have not run on a host with systemd or against a container engine**.

**Batch P2-H (2026-12-23, code commit `0b7c0e0`):** the remaining backend findings of this report (R2-5.2): P2-AUD-12, P2-CLU-04, P2-CLU-05, P2-CLU-06, P2-CLU-08, P2-CLU-09, P2-ENT-07, P2-ENT-10, P2-ENT-11, P2-ENT-12, P2-ENT-13, P2-ENT-14, P2-GRP-07, P2-GRP-08, P2-GRP-09, P2-GRP-13, P2-GRP-14, P2-GRP-17, P2-JOB-10, P2-JOB-11. Seventeen findings of the batch are fixed, the two collections of small notes (P2-CLU-09, P2-AUD-12) in part, and P2-GRP-17 is left as it is; each carries its remediation line. Backend suite: 1,157 tests, 0 failures. Not verified here: Active Directory and OpenLDAP (P2-ENT-11 to P2-ENT-14), a pooler in transaction mode (P2-CLU-04), the real governance console (P2-GRP-09, P2-GRP-13).

**Batch P2-I (2026-12-23, code commits `aa145b8` to `84553d8`):** the remaining frontend findings of this report (R2-5.3): P2-FEC-08, P2-FEC-11, P2-FEC-12, P2-FEC-13, P2-FEC-15, P2-FEC-16, P2-FEP-07, P2-FEP-08, P2-FEP-09, P2-FEP-11, P2-FEP-12, P2-FEP-13, P2-FEP-14, P2-FEP-15, P2-FEP-18. Thirteen are fixed and two in part (P2-FEC-08: labels are asked for 50 values at a time, but still for every value; P2-FEC-15: two rare date differences are left where the browser is the stricter side, and one statement of the finding about the server is corrected). Only the web client and the shared validation package changed. Each finding has its remediation line; the log is in REMEDIATION_PLAN (Batch P2-I) and the results, with ten checks in a browser, in TESTING_AND_BENCHMARK_PLAN §7.16.

**Batch P2-J (2026-12-23, code commits `003bd83` to `f86ead6`):** the last batch of the plan (R2-5.4, the remaining test-suite hygiene, and R2-5.5, the informational deployment notes). One finding of this report was in it, P2-INF-20: of its 18 notes, 9 are resolved, 2 are resolved in their main point with the rest accepted, 3 are answered in the documentation, and 4 are recorded as accepted, each with its reason in the finding's remediation line. Two findings were made during the batch, both by tests the batch added, and are fixed in it: P2-GRP-18 (Low: when a run of the membership-expiry job outlasted its 30-minute lock, a second replica's run joined it and the end of one membership was audited, counted and sent to webhooks twice) and P2-FEP-19 (Low: six pages scrolled sideways in a window 320 CSS pixels wide). The log is in REMEDIATION_PLAN (Batch P2-J) and the results in TESTING_AND_BENCHMARK_PLAN §7.17.

**Final verification (Stage 9, 2026-12-23).** All functional findings of the second pass have a recorded outcome. Not fixed in full: P2-FEP-17 part (b) (two administrators saving the same configuration: the later save wins without a warning), P2-FEC-08 and P2-FEC-15 (remainders noted in each), P2-AUD-12 and P2-CLU-09 (informational notes), and P2-GRP-15, P2-GRP-16 and P2-GRP-17, left as they are by decision. The regression tests of every fixed finding are in the suites that passed 20 runs in a row on the final code (TESTING_AND_BENCHMARK_PLAN §7.17 and §7.18).

No functional finding of this pass is rated Critical or High. Fifteen are Medium. The ones with the widest effect:

- **P2-GRP-03:** one stored access request with a NUL character in its reason stops `v0.0.14` and later from starting on the shared database, and any user of an older release can plant it.
- **P2-ENT-01:** a directory write whose answer arrives late is sent a second time; the change is made but reported and audited as failed.
- **P2-FEP-01:** the analysis and dashboard editors keep the previous item's form when the URL changes; Save overwrites the other item.
- **P2-AUD-03 with P2-FEP-03:** an audit export cut short by the search budget is delivered and reported as complete.
- **P2-JOB-04:** a comparison of sources above the scan limit reports unread entries as "missing from a source".

### P2.1 Summary

| ID | Finding | Severity | Confidence | Against the first audit | Effort |
|---|---|---|---|---|---|
| P2-AUD-03 | An audit export that the search budget cut short is delivered as if complete | Medium | Confirmed by code analysis (reviewer's probe) | First-pass gap, easier to hit since Batch C | S |
| P2-AUD-05 | The Splunk HEC forwarder has no write deadline and no abort, so a collector that stops reading stalls delivery for good and without an alert | Medium | Confirmed (reviewer's probe); no real collector | First-pass gap (AUD-05 was fixed for syslog only) | S |
| P2-ENT-01 | A write whose answer is late is sent a second time; the change is made, reported as failed, audited as failed, and never passed on | Medium | Confirmed | First-pass gap | M |
| P2-FEC-01 | Emptying a directory-search drop-down's "Search base" or "Stored value" crashes the form editor and loses the unsaved form | Medium | Confirmed | First-pass gap | S |
| P2-FEC-04 | Pattern translation turns `\s-` and `\v-` inside a character class into a range: the browser refuses values the server accepts (hyphenated names, phone numbers) | Medium | Confirmed | Fix incomplete (FE-04) | S |
| P2-FEC-05 | The chart editor's LDAP filter cannot hold a typed space, so a filter such as `(title=Software Engineer)` silently becomes `(title=SoftwareEngineer)` | Medium | Confirmed | First-pass gap | S |
| P2-FEP-01 | The analysis editor and the dashboard editor keep the previous item's form when the URL changes to another item; Save overwrites the other item | Medium | Confirmed | First-pass gap | S |
| P2-FEP-02 | The Permissions page (and the Data analysis pages) need `/api/admin/definitions`, which the server gives only with the `form-builder` feature | Medium | Confirmed | First-pass gap | S–M |
| P2-FEP-03 | The audit export says "Exported N events" when the export was cut short | Medium | Confirmed | First-pass gap | S |
| P2-FEP-05 | Add-grant keeps listing the previous directory's people after the subject directory is changed; picking one stores a grant for the same login in the other directory | Medium | Confirmed | First-pass gap (FE-05 class) | S |
| P2-FEP-06 | The form editor throws away the warnings the server returns on save, including the one that says self service has just been turned off | Medium | Confirmed | First-pass gap | S |
| P2-GRP-03 | One stored request that PostgreSQL rejects stops the upgraded release from starting; any user of the older release can plant it | Medium | Confirmed | New (Batch O) | S |
| P2-GRP-04 | A list of governed groups asks the console about only 16 of them per call, even when the console is fast, so most groups show no "Request access" on first view | Medium | Confirmed | Fix incomplete (GRP-01) | S |
| P2-JOB-03 | Every quick metrics request leaves a finished job behind, and the 500-job cap evicts the oldest finished job of any user | Medium | Confirmed (reviewer's run) | First-pass gap | S |
| P2-JOB-04 | A comparison of sources larger than the scan limit reports the entries it did not read as "missing from a source" | Medium | Confirmed (reviewer's run) | First-pass gap | M |
| P2-AUD-06 | Retention deleting rows while the integrity check walks the shared store gives a false "Broken" alert | Low | Confirmed (reviewer's probe) | Fix incomplete (AUD-10), shared database only | S |
| P2-AUD-07 | One audit append made on an interrupted thread leaves the file store failing every later append until a restart | Low | Confirmed (reviewer's probe) for the mechanism | Regression (Batch M) | S |
| P2-AUD-09 | The integrity check crashes instead of reporting "Broken" on a short forged line | Low | Confirmed (reviewer's probe) | First-pass gap | S |
| P2-AUD-10 | When the cut after a failed sync also fails, the file store reuses the sequence number and the chain is broken for good | Low | Confirmed (reviewer's probe with injected failures) | New (Batch M) | S |
| P2-AUD-11 | The stdout and file outputs always show "delivered up to the head, backlog 0", even after lines were dropped | Low | High confidence | New (Batch M) | S |
| P2-CLU-04 | The leader never checks that it still holds the lock; behind a transaction-mode pooler two replicas lead, and the README says nothing about poolers | Low | Potential | First-pass gap | S |
| P2-CLU-05 | A webhook whose host no longer resolves, or now resolves to a refused address, cannot be disabled or edited, only deleted | Low | Confirmed | First-pass gap, sharpened by HOOK-05 | S |
| P2-CLU-06 | A license upload that fails after the license was stored answers 500 and leaves no audit event | Low | High confidence | New (Batches I and L) | S |
| P2-CLU-07 | A result saved after its analysis was deleted comes back and is never removed | Low | Confirmed | Fix incomplete (CLU-06) | S |
| P2-CLU-08 | Migrations run on a connection with no read timeout and no lock timeout | Low | Confirmed | Recorded as deliberate; consequences were not | S |
| P2-ENT-07 | Import: an LDIF record with several values for a single-valued field keeps the first and drops the rest without a word; an import that stops early leaves no `data.imported` event | Low | Confirmed (reviewer's probe) | First-pass gap | S |
| P2-ENT-10 | A sponsor's renewal is "add the new date, delete the old one" with the permissive control: two renewals at once leave two end dates | Low | Confirmed (reviewer's probe) | First-pass gap | S |
| P2-ENT-11 | Only `member`, `uniqueMember` and `memberUid` are protected against a partial (ranged) read: another attribute returned in ranges looks empty and a save replaces it | Low | Potential | First-pass gap | S |
| P2-FEC-08 | Labels of a multi-valued directory drop-down are requested in one URL: above 200 values the server refuses, and every add or remove asks for all of them again | Low | Confirmed | First-pass gap | S |
| P2-FEC-11 | `LineChart` throws while rendering if its data gets shorter while a point is highlighted | Low | Confirmed | First-pass gap | S |
| P2-FEC-12 | A failed person search in the group pages shows nothing | Low | Confirmed | Fix incomplete (FE-15) | S |
| P2-FEC-13 | Every 401 of a burst runs the full "session gone" handling, including its own `/api/auth/me` | Low | Confirmed | New | S |
| P2-FEP-07 | DirectoryPage search/URL sync (FE-10 fix) re-applies a stale search when the URL changes again within the 300 ms debounce | Low | Confirmed | Fix incomplete (FE-10) | S |
| P2-FEP-08 | Metrics overview says "Directory not found" while the summary is being computed in the background, and when it failed | Low | Confirmed | First-pass gap | S |
| P2-FEP-09 | Request failures and out-of-range pages are shown as "nothing here" on pages the FE-15 fix did not cover | Low | Confirmed | Fix incomplete (FE-15) | S |
| P2-FEP-11 | Explorer ignores a navigation to another chart (`?w=`) while it is open and rewrites the URL back | Low | High confidence | First-pass gap | S |
| P2-FEP-12 | In the directory list, clicking an e-mail, phone or web link in a cell also opens the entry | Low | High confidence | First-pass gap | S |
| P2-FEP-13 | A failed license status request is shown as "not licensed"; the "License installed" confirmation is lost on first install; an unreadable file is an unhandled rejection | Low | Confirmed | First-pass gap (third item: FE-17 class) | S |
| P2-FEP-14 | The audit-token secret dialog can be closed by Escape or a click outside; the secret is shown once | Low | Confirmed | First-pass gap | S |
| P2-FEP-15 | Definition editor: choosing "Read-only white pages" and then going back leaves "every signed-in user can read" on; a definition whose LDAP directory is no longer configured is silently pointed at the first directory | Low | Confirmed | First-pass gap | S |
| P2-GRP-07 | The file import marks itself done when a replica has no file, so the file of the installation that ran alone is never imported | Low | Confirmed | New (Batch O) | S |
| P2-GRP-08 | A passing failure while removing an expired member postpones the removal by 24 hours | Low | Confirmed | Consequence of the GRP-23 fix | S |
| P2-GRP-09 | A governed request whose submission times out is discarded, and the retry carries a new `Idempotency-Key` | Low | Confirmed | Fix incomplete (GRP-04) | M |
| P2-GRP-13 | Governed requests in a console state the portal does not know stay open for ever; the "not found" safeguard passes when lookups work but requests answer 404 | Low | Potential | Fix incomplete (GRP-05) | S |
| P2-GRP-14 | An unreadable `GOVERNANCE_TOKEN_FILE` makes every group page fail with 500, including directories that are not governed | Low | Confirmed | First-pass gap | S |
| P2-INF-06 | Every released build calls itself 0.1.0, in `/api/info` and in each audit event | Low | Confirmed | First-pass gap | S |
| P2-INF-09 | The chart cannot be installed with `ldap.url` given as a list, the form its own comments and schema offer | Low | Confirmed | First-pass gap | S |
| P2-INF-10 | Generated secrets are drawn again for the checksum annotations, so the first upgrade restarts both workloads for nothing | Low | Confirmed | New | S–M |
| P2-INF-12 | Native package: settings in `portal.env` that do nothing, a smaller header limit than the container, and an installer that overwrites the site and reports success on a broken one | Low | Confirmed | Fix incomplete (Batch N native package); installer points are a first-pass gap | M |
| P2-INF-13 | The pre-upgrade backup archives a live data directory: it aborts when a file changes, and is not a point-in-time copy when it does not | Low | Confirmed | First-pass gap | S |
| P2-INF-21 | A jar built with the Maven wrapper records 1 February 1980 as its build time, the date perpetual licenses' maintenance is checked against | Low | Confirmed for wrapper builds; Potential for released images | New, found in Batch P2-F | S |
| P2-GRP-18 | The end of one membership is handled by two replicas when a run of the job outlasts its lock: audited, counted and sent to webhooks twice | Low | Confirmed | First-pass gap, found in Batch P2-J | S |
| P2-FEP-19 | Six pages scroll sideways in a window 320 CSS pixels wide (WCAG 1.4.10, reflow) | Low | Confirmed (Chromium) | First-pass gap, found in Batch P2-J | S |
| P2-JOB-06 | One entry more than the scan limit is analysed, so counts, the "Only the first N" warning and the analysis summaries disagree at the limit | Low | Confirmed (reviewer's run) | First-pass gap | S |
| P2-JOB-07 | Deleting a saved analysis while its run is in progress leaves its stored result behind for good | Low | Confirmed (reviewer's run) | First-pass gap | S |
| P2-AUD-12 | Minor observations (Informational) | Informational | High confidence | Mixed | S |
| P2-CLU-09 | Small notes (Informational) | Informational | Confirmed | Notes | – |
| P2-ENT-12 | A certificate the directory returns as `userCertificate;binary` is not found under a field named `userCertificate` | Informational | Confirmed on the in-memory directory | First-pass gap | S |
| P2-ENT-13 | A sorted window refused with operationsError, protocolError or other fails the list instead of falling back to the portal's sort | Informational | Potential | New (Batch G) | S |
| P2-ENT-14 | The batched DN look-up reports as missing an entry that a single read finds, when the DN names its RDN attribute by OID | Informational | Confirmed (reviewer's probe) | Regression (Batch D) | S |
| P2-FEC-15 | Validation parity, remaining differences found by the differential run (none blocks valid input in practice) | Informational | Confirmed | Residue of FE-04 and FE-12 | – |
| P2-FEC-16 | Smaller observations (each concrete, none urgent) | Informational | Confirmed | New | – |
| P2-FEP-18 | smaller page-level observations | Informational | Confirmed | First-pass gap | – |
| P2-GRP-17 | Notification mail: only ending entries are announced; there is no notice before a group membership ends | Informational | Confirmed | First-pass gap | – |
| P2-INF-20 | Informational notes | Informational | Confirmed | Notes | S each |
| P2-JOB-10 | "Seen" set through another replica never reaches the replica that owns the job | Informational | High confidence | New (Batches F and J) | S |
| P2-JOB-11 | A findings page number large enough to overflow returns the first page | Informational | Confirmed (reviewer's run) | First-pass gap | S |

### P2.2 Regression tests

Each finding below ends with a regression test or a measurement. The tests to write first, because they pin behaviour that a fix in another finding could break:

| Finding | Test |
|---|---|
| P2-GRP-03 | A stored document with a NUL in a reason: the store starts, imports the other requests, logs the refused one; a new request with a NUL is refused with 400 |
| P2-ENT-01 | A directory stand-in whose first write answer is late: each kind of write reaches the directory once, and the portal reports and audits the outcome that happened |
| P2-FEP-01 | Render the editor on item A, navigate to item B by link, Save: the request goes to B with B's values |
| P2-AUD-03 | An export whose search is cut short answers with an error or carries the truncation header, and the `audit.exported` event records it |
| P2-JOB-04 | Two sources above a lowered scan limit: no key is reported missing from a source that was not read to the end |

### P2.3 Findings (full format)

Evidence lines name throwaway probe programs and sessions (`ProbeX`, `p3`, "session 2"). Those were written against the compiled classes or the demo server and were not committed; each finding's "What happens" gives the inputs needed to repeat it. The line "Classification (lead)" is the audit's rating; where a reviewer's own line differs, the lead's line applies.

#### P2-AUD-03: An audit export that the search budget cut short is delivered as if complete

- **Classification (lead):** severity **Medium**, confidence **Confirmed by code analysis (reviewer's probe)**, effort S. First-pass gap, easier to hit since Batch C.
- **Status:** first-pass gap (the `truncated` flag of `matches()` was already unused at `5792c26`), made much easier to hit by the
  20 s budget added in Batch C (item 2.9).
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): owner's decision of 2026-12-22: deliver, marked partial. `AdminAuditController.export` treats an export as partial when it reached its limit or the search was cut short (scan budget or time limit): the file is named `audit-<date>-partial.<format>`, the response carries `X-Audit-Truncated: true`, and `audit.exported` gets `details.truncated` and the severity `warning`. Test: `AuditLogTest.anExportThatWasCutShortSaysSo`.
- **Category / Severity / Confidence:** Functional correctness (compliance export) / **Medium** / **Confirmed**: by code analysis
  that is conclusive (`Matches.truncated()` has no reader anywhere in `backend/src/main` or `web/src`), and `ProbeExportCut` shows
  the cut happening.
- **Location:** `web/AdminAuditController.java:120-130` (`export`); `audit/AuditSearch.java:119-143` (`matches`);
  `web/src/api/hooks.ts` `downloadAuditExport` (reads only `X-Audit-Count`).
- **What happens:** an administrator exports "everything that happened to entry X" or "all deletions this year". `matches()`
  stops after 20 s or `ENS_AUDIT_QUERY_MAX_SCAN` events and returns `truncated=true`. The controller writes the events it has, sets
  `X-Audit-Count`, and sets `X-Audit-Limited` only for the 100,000-event cap. Nothing in the response, in the `audit.exported`
  event (`count`, `limited`), or in the UI ("Exported 49 events as CSV.") says the file is incomplete. In the probe the export
  search returned 49 of 80 matching events with `truncated=true, limited=false`. The UI also ignores `X-Audit-Limited`.
- **Root cause:** the export predates the budget and only ever reported the row cap.
- **Impact:** silent data loss in the artefact handed to an auditor; more likely the larger the store (see P2-AUD-02 for where the
  cut falls) and when another search is running.
- **Code excerpt** (`AdminAuditController.java`):
  ```java
    AuditSearch.Matches m = search.matches(query, AuditSearch.MAX_EXPORT);
    AuditLog.Draft event = audit.event("audit.exported").target("audit-log", audit.product(), "Audit log")
        .detail("format", format).detail("count", m.events().size()).detail("limited", m.limited());
  …
    response.setHeader("X-Audit-Count", String.valueOf(m.events().size()));
    if (m.limited()) response.setHeader("X-Audit-Limited", "true");
  ```
- **Recommended fix:** refuse rather than deliver a partial file when `m.truncated()`: answer 422/503 with "the export did not
  finish within the search time; narrow the time range" (an export is asked for to be complete). If a partial file must be
  possible, set `X-Audit-Truncated: true`, record `truncated` in `audit.exported`, and make the UI say so for both headers.
- **Effort / Regression risk:** S / Low.
- **Regression test:** `AdminAuditController` test with `search.budgetNanos = 1` (the field tests already shorten): the export
  answers with the error (or the header and the `truncated` detail); UI test that the toast warns on either header.
- **Evidence:** code read; `grep -n truncated web/AdminAuditController.java` has no match; `ProbeExportCut`.
- **Lead verification:** Not re-run by the lead. Same symptom family as P2-FEP-03 (the export message ignores `X-Audit-Limited`); fix the server and the page together.

#### P2-AUD-05: The Splunk HEC forwarder has no write deadline and no abort, so a collector that stops reading stalls delivery for good and without an alert

- **Classification (lead):** severity **Medium**, confidence **Confirmed (reviewer's probe); no real collector**, effort S. First-pass gap (AUD-05 was fixed for syslog only).
- **Status:** first-pass gap (the code is older than `5792c26`; same class as AUD-05, which was fixed for syslog only).
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): `SplunkHecForwarder` sends through `java.net.http.HttpClient` with one deadline for the whole request (twice the forwarder's time-out: connecting, sending and the answer), so a collector that accepts the connection and stops reading fails the batch in time; stopping the output cancels a send in progress; at most 8 KB of an answer are read. Test: `SplunkStallTest` (8, plain and TLS).
- **Category / Severity / Confidence:** Reliability / **Medium** / **Confirmed** by probe for the mechanism and the size threshold
  on this kernel; a real collector or load balancer was not available.
- **Location:** `audit/SplunkHecForwarder.java:110-143` (`send`; timeouts at `:119-120`, the write at `:126-128`);
  `audit/AuditForwarder.java:84` (`abort()` is empty and `SplunkHecForwarder` does not override it), `:103-125` (`stop`),
  `:159-178` (`deliverOnce`: a failure is recorded only when `send` returns).
- **What happens:** `HttpURLConnection` has connect and read timeouts but none for writing. `out.write(body)` blocks when the peer
  has completed the handshake and then stops reading (a hung indexer, a load balancer with no healthy backend, a blocked HEC
  queue) and the batch is larger than what the socket buffers take. Probe, peer advertising an Ethernet-sized MSS (1460) and
  never reading, `timeoutMillis` 2,000: batches of 87, 147 and 317 KB failed after 2 s with "Read timed out" (the whole body fitted
  in the buffers), batches of 617 KB and more were still inside `Socket$SocketOutputStream.write` after 8 s, and stayed there
  after `interrupt()` and `abort()`. A batch is up to 100 events, so the threshold on this kernel is an average event size
  somewhere between 3 and 6 KB (entry creations and imports with many attributes, each value kept up to 1,000 characters).
  While blocked:
  - `failed()` never runs, so `lastError`, `failingSince`, the `ens.audit.forward.failures` counter and the
    `audit.delivery-failed` alert after 15 minutes all stay silent; the status page shows only a growing backlog.
  - the cursor does not move, so retention (which keeps what an output has not delivered) stops pruning.
  - `stop()` interrupts, calls the empty `abort()`, waits 5 s and gives up; on a leader change the thread stays blocked on the old leader.
  A peer that vanishes without closing the connection is bounded only by TCP retransmission (minutes), not by `timeoutMillis`.
- **Root cause:** blocking socket write with no deadline; `abort()` not implemented for this forwarder.
- **Impact:** silent loss of SIEM delivery until someone notices the backlog; the audit disk or table then grows without retention.
- **Code excerpt** (`SplunkHecForwarder.java`):
  ```java
      c.setConnectTimeout(timeoutMillis);
      c.setReadTimeout(timeoutMillis);
  …
      c.setFixedLengthStreamingMode(body.length);
      try (OutputStream out = c.getOutputStream()) {
        out.write(body);
      }
  ```
- **Recommended fix:** keep the connection of the send in progress in a volatile field; override `abort()` to call
  `disconnect()` on it (it closes the socket, which ends a blocked write); arm the same kind of deadline the syslog forwarder uses
  (`CompletableFuture.delayedExecutor(timeoutMillis, …)` calling `disconnect()`, cancelled when the write returns) and turn the
  resulting `SocketException` into `IOException("HEC did not accept the batch within …")` so `failed()` records it. Alternatively
  move to `java.net.http.HttpClient` with `HttpRequest.timeout(...)` (also the first pass's AUD-19 suggestion). Bound the success
  body too: `in.readAllBytes()` at `:138` reads whatever the peer sends.
- **Effort / Regression risk:** S / Low.
- **Regression test:** a `ServerSocket` on a free port that accepts and never reads, a batch over 5 MB, `timeoutMillis` 500:
  `send` must throw within 2 s and `status().lastError()` must be set; `stop()` must end the thread within `stopWaitMillis`.
- **Evidence:** `ProbeSplunkStall`, `ProbeSplunkStall2`; `sysctl net.ipv4.tcp_wmem` on this machine: `4096 16384 4194304`.
- **Lead verification:** Not re-run by the lead.

#### P2-ENT-01: A write whose answer is late is sent a second time; the change is made, reported as failed, audited as failed, and never passed on

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort M. First-pass gap.
- **Status:** first-pass gap (code older than 5792c26: `git log -S` puts the retry setting in `cffdea8`). Batch C's health check decides when it happens, and Batch E's message ("so it was not saved") is what makes the answer false.
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): the pool retries only searches and compares (`LdapDirectory`: `setRetryFailedOperationsDueToInvalidConnections` for SEARCH and COMPARE). Every write goes through `write(what, dn, send, readBack)`: sent once; when no answer comes back (a time-out, a dropped connection) the entry is read to see what happened. The change is there: the request succeeds. It is not there and the connection was found dead (`SERVER_DOWN`, the stale pooled connection case): sent once more, and if that is refused the entry is read again, because the first may have arrived after all. Anything else: `DirectoryException.unconfirmed` (503, a message to look at the entry first), and `EntryService.audited` records `details.outcome` `unconfirmed` on the failed event. A refusal by the directory itself is reported as before. Tests: `LostAnswerTest` (8), `LostAnswerApiTest` (1).
- **Category / Severity / Confidence:** Reliability, audit integrity / Medium / Confirmed by probe at the `LdapDirectory` level (`p1/RetryProbe2.java`); the audit and follow-up consequences in `EntryService` by conclusive code analysis.
- **Location:** `backend/src/main/java/com/winllc/dsp/ldap/LdapDirectory.java:308` (`pool()`; the health check at 317-318), used by `add` (686), `modify` (698), `modifyValues` (727, 734), `rename` (963), `delete` (975); `service/EntryService.java:1405-1424` (`audited`), `1189-1202` (`writeAsRead`); `ldap/DirectoryException.java:67-69`.
- **What happens:** The pool is told to retry every kind of operation on a new connection when the first connection turns out to be invalid. With the health check added in Batch C, "invalid" means: the operation ended with a result that marks the connection unusable (a client-side time-out, a dropped connection, or result codes 1, 2, 51, 52, 80) and the root DSE read on the same connection then also failed within `LDAP_TIMEOUT_MS`. A write the directory has already applied, whose answer did not arrive in time, is therefore sent again. Nobody needs to do anything unusual: any save, create, rename, delete, member change, import row or scheduled change made while a server stalls, restarts or fails over. The second request then fails because the first succeeded:
  - create: 409 "An entry with that name already exists" (the entry was just created);
  - delete and rename: 404 "The entry does not exist" (it was deleted / renamed);
  - a save with the assertion control: 409 "The entry was changed by someone else while this change was being saved, so it was not saved" (it was saved; `writeAsRead` reads the entry again, sees its own change as someone else's and rethrows);
  - a plain member ADD: 400 "value already exists".

  In each case `EntryService.audited` records the event as `failure`, no `EntryChanged` is published (no webhook, no `EntryListCache` invalidation, no group follow-ups such as closing the requests of a deleted group), and for a rename the "partially saved" answer names the old DN as where the entry "is now".
- **Root cause:** `setRetryFailedOperationsDueToInvalidConnections(true)` covers ADD, MODIFY, MODIFY DN and DELETE, which are not idempotent, and the code treats the second attempt's refusal as the outcome of the operation.
- **Impact and growth:** Each occurrence leaves a directory change with an audit event that says it failed, and tells the user something untrue. It needs the connection to stay silent for about twice the time-out (20 s with the default 10 s), so it clusters around directory incidents, exactly when several users retry. With a fail-over set the second attempt may go to another server; whether replication then produces a conflict entry was not verified.
- **Code excerpt:**
  ```java
        LDAPConnectionPool created = new LDAPConnectionPool(serverSet, bind, 1, Math.max(1, settings.poolSize()), track);
        created.setRetryFailedOperationsDueToInvalidConnections(true);
  ```
  ```java
    } catch (DirectoryException e) {
      event.failed(e.getMessage());
      count(operation, "failure");
      throw e;
  ```
- **Recommended fix:** Retry only reads at the pool (`setRetryFailedOperationsDueToInvalidConnections(EnumSet.of(OperationType.SEARCH, OperationType.COMPARE))`). For writes, retry in `LdapDirectory` only when the connection was found closed before the request went out, never after a time-out. When a write ends with a time-out or a dropped connection, read the entry back before deciding the outcome (present after an add, absent after a delete, at the new DN after a rename, the written values after a modify) and record the event as done, or with a detail such as `outcome: unconfirmed` when that read fails too.
- **Effort / Regression risk:** M / Medium (a stale pooled connection would again fail a first write once; the 60 s background check and the 10 minute connection age keep that rare).
- **Regression test or measurement:** In the style of `LdapPoolTest`: an `InMemoryOperationInterceptor` that sleeps 2.5 × the time-out in the first `processAddResult` (and likewise modify, delete, modify DN); assert the server processed one request of that kind. At the API level (`ApiTestSupport`, `embedded.intercept`): delete an entry with the answer delayed; assert the audit log has no `entry.delete` with outcome `failure` for an entry that is gone, and that `EntryChanged` was published.
- **Evidence:** `p1/RetryProbe2.java`, time-out 1,000 ms, pool of 4, the first answer to each write delayed (output as printed; the port is the probe's random one):
  ```
  supportsAssertions=true
  0 add, answer 1.3 s late (health check answered in time): threw DirectoryException code=UNAVAILABLE http=503: Directory server unavailable: A client-side timeout was encountered while waiting 1001ms for a response to add request with message ID 4 for entry 'cn=a0,ou=people,dc=example,dc=com' from server 127.0.0.1:44475.
     write requests the server processed: 1, took 1317 ms
     entry exists = true
  1 add, answer 2.5 s late: threw DirectoryException code=ALREADY_EXISTS http=409: An entry with that name already exists
     write requests the server processed: 2, took 2022 ms
     entry exists = true
  2 modify (plain) ADD member, answer 2.5 s late: threw DirectoryException code=SCHEMA_VIOLATION http=400: Unable to modify entry 'cn=g,ou=people,dc=example,dc=com' because an error occurred while attempting to apply the requested modifications:  Unable to update entry cn=g,ou=people,dc=example,dc=com:  Unable to add value 'cn=y' for attribute member because that value already exists in the entry.
     write requests the server processed: 2, took 2011 ms
     member = [cn=x, cn=y]
  3 modifyValues REPLACE sn with assertion (sn=old), answer 2.5 s late: threw DirectoryException code=CHANGED http=409: The entry was changed by someone else while this change was being saved, so it was not saved. Reload the entry and make the change again.
     write requests the server processed: 2, took 2009 ms
     sn = new
  4 delete, answer 2.5 s late: threw DirectoryException code=NO_SUCH_OBJECT http=404: The entry does not exist
     write requests the server processed: 2, took 2011 ms
     entry exists = false
  5 rename, answer 2.5 s late: threw DirectoryException code=NO_SUCH_OBJECT http=404: The entry does not exist
     write requests the server processed: 2, took 2053 ms
     renamed entry exists = true
  ```
  Limits of the probe: the in-memory server handles one connection's requests in turn, so its health check waits behind the late answer. A real directory answers the root DSE read at once while only the write is slow, and then nothing is re-sent (line 0 shows that path: one request, 503, change applied). So on a real directory the re-send needs the whole connection or server to be silent for about twice the time-out, not just one slow write. The SDK also sends an abandon request when an answer is late (`setAbandonOnTimeout(true)`); the in-memory server does not act on it, and a real directory may or may not for a write it is already applying (not verified). Line 0 is a smaller form of the same problem that the read-back would fix: a timed-out write that was applied is audited as failed.
- **Lead verification:** The lead re-ran the reviewer's probe against the compiled classes: with an answer 2.5 times the timeout late, the directory processed each write twice. The portal then reported an add as 409 already exists, a guarded modify as 409 "changed by someone else … not saved" although it was saved, and a delete and a rename as 404 although done. Code read at `LdapDirectory.java:308`.

#### P2-FEC-01: Emptying a directory-search drop-down's "Search base" or "Stored value" crashes the form editor and loses the unsaved form

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap (both halves are older than `5792c26`: `set` is from `13531b3`, the lint lines from `cffdea8`)
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): `DirectorySearchConfig` keeps a required setting (search base, filter, stored value, displayed label) as empty text when it is emptied, and its inputs tolerate a missing one; `lintForm`, `FieldInput`, `DirectorySearchSelect` and the definition editor no longer call a method on a missing setting, so the form editor reports "needs a base DN" instead of going blank. Tests: two cases in `form-editor.test.tsx`.
- **Category / Severity / Confidence:** Functional bug, data loss in the UI / Medium / Confirmed. The throw is confirmed by a probe of the real `lintForm` with the component's own `set` logic; that the editor calls `lintForm` during render is conclusive code reading. Not run in a browser.
- **Location:** `web/src/components/DirectorySearchConfig.tsx:28-32` (`set`), `:46`, `:60`; `shared/src/schema.ts:131-132` (`lintForm`); `web/src/pages/admin/FormEditorPage.tsx:381`. Also `web/src/components/FieldInput.tsx:39` (`optionLabel`) for the same missing key.
- **What happens:** An administrator edits a form, opens a field whose options come from a directory search, and clears the Search base (select all, Delete; or backspace to empty) before typing or pasting another one.
  1. The input's `onChange` calls `set('baseDn', '')`.
  2. `set` deletes the key for an empty string, so the drop-down source now has no `baseDn` at all.
  3. `FormEditor` re-renders and calls `lintForm(form, index)` inside `useMemo`.
  4. `lintForm` evaluates `f.dropdown.baseDn.trim()` on `undefined` and throws `TypeError`.
  5. The page's error boundary replaces the editor with "Something went wrong on this page". The only action is Reload. Every unsaved change to the form is gone.

  The same happens when "Stored value" is emptied (`valueAttribute`). A new drop-down does not crash at first, because `setSource('ldap')` creates it with `baseDn: ''` present; the crash needs one character typed and removed, or an existing base cleared.
- **Root cause:** `set` treats every key as optional and removes empty ones, but `baseDn`, `filter`, `valueAttribute` and `labelAttribute` are required strings in `DropdownSource`, and `lintForm` (and `optionLabel`, `DirectorySearchSelect`) dereference them without a guard.
- **Impact:** Any administrator building or fixing a form. Loss is the whole editing session of that form. Not load-dependent.
- **Code excerpt:**
  ```ts
  // DirectorySearchConfig.tsx
  const set = <K extends keyof Ldap>(k: K, v: Ldap[K]) => {
    const next = { ...value, [k]: v };
    if (v === undefined || v === '' || (Array.isArray(v) && v.length === 0)) delete next[k];
    onChange(next);
  };
  ...
  <input id={id('base')} className="input mono" value={value.baseDn} onChange={(e) => set('baseDn', e.target.value)} placeholder="ou=people,dc=example,dc=com" />
  // shared/src/schema.ts
  if (!f.dropdown.baseDn.trim()) errors.push(`Drop down "${f.label}" needs a search base`);
  if (!f.dropdown.valueAttribute.trim()) errors.push(`Drop down "${f.label}" needs a value attribute`);
  ```
- **Recommended fix:** In `set`, never delete the four required keys: keep them as `''`.
  ```ts
  const REQUIRED = new Set<keyof Ldap>(['baseDn', 'filter', 'valueAttribute', 'labelAttribute']);
  const empty = v === undefined || v === '' || (Array.isArray(v) && v.length === 0);
  if (empty && !REQUIRED.has(k)) delete next[k]; else if (empty) (next as Record<string, unknown>)[k] = '';
  ```
  Also make the readers tolerant, since a stored or imported form could lack a key: `!f.dropdown.baseDn?.trim()` and `!f.dropdown.valueAttribute?.trim()` in `lintForm`, `field.dropdown.valueAttribute?.toLowerCase()` in `optionLabel` and `DirectorySearchSelect`.
- **Effort / Regression risk:** S / Low.
- **Regression test:** vitest: render `FormEditorPage` with a form holding one directory-search drop-down, clear the Search base with `userEvent.clear`, expect the editor still shown and the lint error "needs a search base". Same for "Stored value". Unit: `lintForm` with a drop-down missing `baseDn` returns an error instead of throwing.
- **Evidence:** `evidence-lint-crash.txt`:
  ```
  type "o" in Search base -> lint ok, errors: []
  delete it again (Search base empty) -> THROWS TypeError: Cannot read properties of undefined (reading 'trim')
  Stored value: backspace -> "" -> THROWS TypeError: Cannot read properties of undefined (reading 'trim')
  ```
  No existing test types into these fields (`grep` for "Search base", "Stored value", `DirectorySearchConfig` under `web/src/**/__tests__` and `web/e2e` finds nothing).
- **Lead verification:** Code read by the lead (`DirectorySearchConfig.tsx:28-32` deletes an emptied key; `shared/src/schema.ts:131-132` calls `.trim()` on it); the throw is the reviewer's probe. Not run in a browser.

#### P2-FEC-04: Pattern translation turns `\s-` and `\v-` inside a character class into a range: the browser refuses values the server accepts (hyphenated names, phone numbers)

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. Fix incomplete (FE-04).
- **Status:** fix incomplete for FE-04 ("valid input is blocked in the browser")
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): the translation escapes a hyphen that follows a class shorthand inside a character class (`\s-`, `\w-`, `\d-`, `\p{L}-`, …), which the server reads as a literal hyphen and the browser's `u` mode refused. Eight patterns were added to `shared/fixtures/validation-parity.json`, and `[\w-z]+` moved from "skipped in the browser" to "checked"; both sides agree on every case (`ValidationParityTest`, `validation-parity.test.ts`: 102).
- **Category / Severity / Confidence:** Functional bug, browser and server disagree / Medium / Confirmed by differential probe against the real `FormValidator`.
- **Location:** `shared/src/validation.ts:97-99` (`JAVA_SPACE`, `JAVA_VERTICAL`), `:130-136` (`escape`, cases `s` and `v`), and the class loop of `translate` that copies an unescaped `-` as it is.
- **What happens:** Inside a class the translator replaces `\s` by the literal characters `\t\n\v\f\r ` (ending in a space) and `\v` by a list ending in `\u2029`. If the pattern's next character is `-`, as in the very common `[A-Za-z\s-']+`, the output is `[A-Za-z\t\n\v\f\r -']+`: a range from space to apostrophe. Java reads the same class as letters, whitespace, a literal hyphen and an apostrophe.
- **Root cause:** A class shorthand is expanded to literal characters without protecting a following hyphen. In Java a hyphen after `\s` is literal.
- **Impact:** For a form field with such a pattern:
  - the browser rejects values the server accepts, and `EntryForm.submit` stops on client errors, so the entry cannot be saved from the portal at all: "Mary-Jane" under `[A-Za-z\s-']+`, "555-1234" and "+1 (555) 123-4567" under `[0-9\s-()+]+`;
  - the browser accepts values the server then refuses ("a!b", "a#b"), which shows as a late server error.

  The form editor shows no warning, because the pattern translates and compiles. The parity fixture has no such pattern.
- **Code excerpt:**
  ```ts
  const JAVA_SPACE = '\\t\\n\\v\\f\\r ';
  ...
  case 's':
    return inClass ? JAVA_SPACE : `[${JAVA_SPACE}]`;
  ...
  case 'v':
    return inClass ? JAVA_VERTICAL : `[${JAVA_VERTICAL}]`;
  ```
- **Recommended fix:** In the class loop, after an escape that expanded to a set (`\s`, `\v`) or is a class shorthand (`\d`, `\w`, `\p{..}`), emit a following `-` as `\-`. Symmetrically, if a `-` is followed by such an escape, emit `\-` or throw `NotPortable`. Add `[A-Za-z\s-']+`, `[0-9\s-()+]+`, `[\w\s-.]+` and `[^\s-~]+` with values to `shared/fixtures/validation-parity.json`, which both test suites read.
- **Effort / Regression risk:** S / Low.
- **Regression test:** the fixture additions above (they fail today in `validation-parity.test.ts` and pass in `ValidationParityTest`).
- **Evidence:** `evidence-pattern-date-parity.txt`, for example:
  ```
  !! browser=0 server=1  pattern "[A-Za-z\\s-']+" value "Mary-Jane"   js: ^(?:[A-Za-z\t\n\v\f\r -']+)$
  !! browser=1 server=0  pattern "[A-Za-z\\s-']+" value "a!b"
  !! browser=0 server=1  pattern "[0-9\\s-()+]+" value "555-1234"
  !! browser=0 server=1  pattern "[^\\s-~]+" value "abc"
  ```
- **Lead verification:** Checked by the lead: the translated class `[A-Za-z\t\n\v\f\r -']` refuses "Mary-Jane" in JavaScript; `shared/src/validation.ts:97,130` produce it.

#### P2-FEC-05: The chart editor's LDAP filter cannot hold a typed space, so a filter such as `(title=Software Engineer)` silently becomes `(title=SoftwareEngineer)`

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap (code from `a938052`, older than `5792c26`)
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): the editor no longer tidies the chart while it is typed: `normalizeWidget(…, { editing: true })` leaves the filter as typed (the pages still trim it where a chart is computed, saved or put in a link), and the number boxes keep the typed text, pass a number in range on at once and bring any other number (also one written as -5, 3.5, 1e3 or 12.0) into range when the box is left. Tests: `web/src/components/__tests__/widget-editor.test.tsx` (8).
- **Category / Severity / Confidence:** Functional bug, silently wrong chart / Medium / Confirmed by probe of the real `normalizeWidget` driven the way the controlled input drives it; that React resets a controlled input to its state value is standard behaviour, not run in a browser here.
- **Location:** `web/src/components/metrics/widgets.ts:68` (`normalizeWidget`); `web/src/components/metrics/WidgetEditor.tsx:80-84` (`update`), `:340` (filter input), `:225-226`, `:293-294`, `:326-328` (number inputs). Used by the explorer and the dashboard editor's chart dialog, which both pass `onChange` straight into state.
- **What happens:** Every keystroke goes through `update`, which stores `normalizeWidget({...value, ...patch})`. `normalizeWidget` trims the filter. When the user types the space after "Software", the stored value is "(title=Software" again, the controlled input is reset to it, and the space is gone. The next letter is appended directly. The result is a syntactically valid filter that matches nothing, so the chart shows zero or "Nothing to show" with no error. Pasting the whole filter works.

  The same normalise-while-typing pattern makes the number inputs fight the user: with "Bins" selected and replaced by "1" the value becomes 2, so 15 cannot be typed that way (it becomes 25); clearing "Show the top" snaps it back to 10.
- **Root cause:** Clean-up meant for saving and for the URL (`trim`, clamps) is applied to the live editing state.
- **Impact:** Anyone building a chart with a filter whose value contains a space (job titles, departments, locations). The output is wrong without any sign.
- **Code excerpt:**
  ```ts
  // widgets.ts
  filter: w.filter?.trim() || undefined,
  // WidgetEditor.tsx
  const update = (patch: Partial<MetricWidget>) => {
    const next = normalizeWidget({ ...value, ...patch });
  ...
  <input id={`${uid}-filter`} className="input mono" value={value.filter ?? ''} onChange={(e) => update({ filter: e.target.value })} />
  ...
  onChange={(e) => update({ bins: e.target.value ? Math.min(50, Math.max(2, Number(e.target.value))) : undefined })}
  ```
- **Recommended fix:** Do not trim in the editing path: keep `filter` as typed in `update` (for example `normalizeWidget` with a `{ editing: true }` option that leaves `filter` alone), and trim where the widget leaves the editor, which already happens (`ExplorerPage` and `DashboardEditorPage` call `normalizeWidget` before evaluating, saving and encoding). For the number inputs keep the raw text in local state and clamp on blur.
- **Effort / Regression risk:** S / Low.
- **Regression test:** vitest with `userEvent.type` into "Extra filter": typing `(title=Software Engineer)` leaves exactly that in the input and in the evaluated widget. Typing "15" into an emptied "Bins" gives 15.
- **Evidence:** `evidence-widget-filter.txt`:
  ```
  typed "(title=Software Engineer)" -> state.filter = "(title=SoftwareEngineer)"
  typed "(&(ou=Human Resources)(l=New York))" -> state.filter = "(&(ou=HumanResources)(l=NewYork))"
  ```
  The existing tests set `filter` as a whole value and never type it.
- **Lead verification:** Code read by the lead (`widgets.ts:68` trims the filter; `WidgetEditor.tsx:80-84` normalises on every change); the lost space is the reviewer's probe. Not run in a browser.

#### P2-FEP-01: The analysis editor and the dashboard editor keep the previous item's form when the URL changes to another item; Save overwrites the other item

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap (the un-keyed state is older than `5792c26`; `AnalysisEditorPage.tsx` last changed 2026-10-13, and Batch R touched `DashboardEditorPage.tsx` without changing this).
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): each page is a loader and an editor, with one editor per item: `DashboardEditorPage` renders `<DashboardEditor key={id}>`; `AnalysisEditorPage` gives every change of address a new editor except the step from "new" to the analysis just created there, whose editor goes on with the run it shows (creating seeds the cache, as updating did); that step is taken once, so a later change of address to the same analysis gets its own editor. The run state (`useAnalysisRun`) lives in the editor. Tests: `web/src/components/__tests__/editor-per-item.test.tsx` (3).
- **Category / Severity / Confidence:** Functional bug, data loss of saved configuration / **Medium** (upper end: silent overwrite, and for dashboards a change of who can see it) / **Confirmed by probe** (both pages).
- **Location:** `web/src/pages/admin/AnalysisEditorPage.tsx:150-177, 205` (`AnalysisEditorPage`); `web/src/pages/metrics/DashboardEditorPage.tsx:65-96` (`DashboardEditorPage`); `web/src/components/analysis/useAnalysisRun.ts:18` (`startedId`); the links that cause it: `web/src/components/jobs/JobsMenu.tsx:69, 137`.
- **What happens:** both pages copy the loaded item into component state once and never again. `PageFrame` puts no `key` on the page, and react-router keeps a component mounted when only a route parameter changes, so going from `/admin/analysis/A` to `/admin/analysis/B` (or `/metrics/dashboards/A/edit` to `/metrics/dashboards/B/edit`) leaves A's form on screen under B's heading and B's URL. The id sent on Save comes from the URL.
  1. An administrator runs two saved analyses (from the list, or one from its editor). The bell menu and the "finished" toast link each job to `/admin/analysis/<id>`.
  2. They open A's result from the bell, then B's from the bell (the natural way to look at two finished runs). The page now shows heading "B", B's results (those are keyed by id), and A's name, sources, filters and rules in the form.
  3. They adjust a rule and press Save: `PUT /api/admin/analysis/B` carries A's definition. B's own definition is gone (only the audit event `analysis.update` still has it).
  For dashboards the link is `/metrics/dashboards/<id>/edit`, produced when an editor preview took longer than the 2 s wait and became a background job; clicking that notification while editing another dashboard shows "Edit <B>" with A's name, description, sharing and charts, and the Save button is enabled at once (it only needs a name).
  The same happens with Back/Forward between two such history entries.
- **Root cause:** state initialised from the first load and guarded by "already loaded", not by which id was loaded: `if (draft) return;` and `if (existing.data && !loaded)`. `FormEditorPage` and `DefinitionEditorPage` avoid this with `<FormEditor key={id ?? 'new'} …>` / `<DefinitionEditor key={id ?? 'new'} …>`.
- **Impact:** one saved analysis or dashboard silently replaced by a copy of another. Dashboard case in the probe: an admins-only dashboard with 2 charts became `shared: true` with 0 charts. Likelihood grows with the number of background jobs an administrator has (large directories make every run and preview a job).
- **Code excerpt:**
  ```tsx
  // AnalysisEditorPage.tsx
  const [draft, setDraft] = useState<AnalysisInput | null>(null);
  ...
  useEffect(() => {
    if (draft) return;
    ...
    else if (existing.data) { const d = toInput(existing.data); setDraft(d); setSaved(JSON.stringify(d)); }
  }, [draft, isNew, defs.data, existing.data, params]);
  ...
  const a = isNew ? await create.mutateAsync(input) : await update.mutateAsync({ id: id!, ...input });
  ```
  ```tsx
  // DashboardEditorPage.tsx
  const [loaded, setLoaded] = useState(isNew);
  useEffect(() => {
    if (existing.data && !loaded) { setName(existing.data.name); ... setLoaded(true); }
  }, [existing.data, loaded]);
  ...
  const d = isNew ? await create.mutateAsync(input) : await update.mutateAsync({ id: id!, ...input });
  ```
- **Probe output (verbatim):**
  ```
  on /A  : heading = "Analysis A" | Name field = "Analysis A"
  on /B  : heading = "Analysis B" | Name field = "Analysis A" | source 1 directory = def-1 | filter = "" | rule rows = 0
  Save   : PUT /api/admin/analysis/B {"name":"Analysis A","description":"weekly check","type":"quality","sources":[{"definitionId":"def-1"}],"quality":{"formRules":true,"rules":[]}}
  B was  : {"name":"Analysis B","sources":[{"definitionId":"def-2","filter":"(objectClass=group)"}],"quality":{"formRules":false,"rules":[{"attribute":"mail","type":"required"}]}}

  on /B/edit: heading = "Edit Dash B" | Name = "Dash A" | charts heading = "Charts (0)"
  Save      : PUT /api/admin/dashboards/B {"name":"Dash A","shared":true,"widgets":[]}
  B was     : {"name":"Dash B","shared":false,"widgets":2}
  ```
  (In the analysis probe the description was edited before Save, because Save is disabled until the draft differs from what was loaded; in the dashboard probe Save was pressed directly.)
- **Recommended fix:** split each page into a loader and an editor keyed by the id, as the form and definition editors do: the outer component reads `useParams`, loads the item, and renders `<AnalysisEditor key={id ?? 'new'} existing={existing.data} />`. The analysis page currently relies on *not* remounting after "create" (`navigate('/admin/analysis/' + a.id, { replace: true })` after `setDraft`), so seed the cache in `create.onSuccess` (`qc.setQueryData(keys.analysis(a.id), a)`, as `update` already does) before keying. Key `useAnalysisRun`'s `startedId` the same way (it lives in the keyed component after the split).
- **Effort / Regression risk:** S / Low (pattern already used twice in the code base).
- **Regression test:** a vitest for each page that renders it under `<Routes>` at `/…/A`, clicks a `<Link>` to `/…/B`, and asserts the name field shows B and that Save sends B's content (my two probes are that test in script form).
- **Evidence:** read both pages, `PageFrame.tsx`, `JobsMenu.tsx`, `useAnalysisRun.ts`; ran `probe-analysis.tsx` and `probe-dashboard.tsx`.
- **Lead verification:** Code read by the lead (`AnalysisEditorPage.tsx:158` `if (draft) return;`, `DashboardEditorPage.tsx:68` `!loaded`, no `key` on the page); the overwrite is the reviewer's probe.

#### P2-FEP-02: The Permissions page (and the Data analysis pages) need `/api/admin/definitions`, which the server gives only with the `form-builder` feature

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S–M. First-pass gap.
- **Status:** first-pass gap.
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): the server side was the wrong one, as the README says. New `GET /api/admin/definition-names` (administrators; no licensed feature): id, slug, name, icon, directory, base DN, mode and whether everyone can read. The Permissions page and the three analysis pages read it instead of the form builder's list. The Permissions page shows "No directory definitions" only when the list was read and is empty; a new analysis shows the error instead of "Loading…". Tests: `LicenseModesTest.namesTheDirectoriesForThePermissionsPageWithoutTheFormBuilder`; two cases in `permissions.test.tsx`.
- **Category / Severity / Confidence:** Functional bug, licensing parity / **Medium** / **Confirmed**: the page state by probe, the server side by code analysis (`@RequiresFeature(LicensedFeature.FORM_BUILDER)` on `AdminDefinitionsController`, and `LicenseModesTest` asserting `"/api/admin/definitions", "form-builder"` refused while `admin.get("/api/admin/grants")` is 200 under a license with only `directory-editor` and `white-pages`). **Not verified:** whether licenses without `form-builder` are issued in practice; the server tests build one.
- **Location:** `web/src/pages/admin/PermissionsPage.tsx:300-314` (`PermissionsPage`); `web/src/pages/admin/AnalysisEditorPage.tsx:158-177`; `web/src/components/Layout.tsx:180-197` (the Permissions and Data analysis menu entries are shown without `form-builder`); backend `web/AdminDefinitionsController.java:29`.
- **What happens:** README: "Core administration (schema, permissions, audit log, banners) needs only a license in effect", and the menu shows *Permissions* whatever the features. With a license that has `directory-editor` but not `form-builder`:
  1. the administrator opens `/admin/permissions`;
  2. `useAdminDefinitions()` gets 403 `feature_not_licensed`, `useGrants()` gets 200;
  3. the page shows the alert "Form builder is not included in this portal's license." and the empty state "No directory definitions — Create a directory definition first." No grant can be viewed, added or revoked in the UI, although `/api/admin/grants` works and the definitions exist and are in use.
  Same dependency elsewhere: `AnalysisEditorPage` for a *new* analysis waits for `defs.data` (`if (isNew && defs.data)`) and shows "Loading…" for ever with a license that has `data-analysis` but not `form-builder`; `AnalysisListPage`/`AnalysisResultsPage` show definition ids instead of names; `AnalysisEditorPage` takes attribute suggestions from `/api/metrics/sources` (feature `metrics`).
- **Root cause:** the pages reuse the form-builder's admin listing as their source of definition names; the server gates that listing by feature, the menu does not.
- **Impact:** on such a license, access to directories cannot be managed from the UI at all (API only). It does not grow with load; it is all-or-nothing per license.
- **Code excerpt:**
  ```tsx
  const defs = useAdminDefinitions();
  ...
  <ErrorAlert error={defs.error ?? grants.error} />
  {!defs.data?.length ? (
    <EmptyState title="No directory definitions" icon={<KeyRound size={28} />}>Create a directory definition first.</EmptyState>
  ```
- **Probe output:** `A (no form-builder): "PermissionsGrant users or directory groups read or write access to specific directory definitions.Form builder is not included in this portal's license.No directory definitionsCreate a directory definition first."`
- **Recommended fix:** decide which side is wrong. Either (server) let administrators read the definition list without `form-builder` (move `GET /api/admin/definitions` out of the class-level gate, or give `GET /api/admin/grants` a companion that returns id, name and directory of every definition) and point `PermissionsPage` and the analysis pages at it; or (client) hide Permissions/Data analysis behind `form-builder` and say so in the README. The first matches the README. In either case `PermissionsPage` must not show "Create a directory definition first" when `defs.isError`, and `AnalysisEditorPage` must show `defs.error` instead of a spinner.
- **Effort / Regression risk:** S–M / Low.
- **Regression test:** backend: extend `LicenseModesTest` so that the list the Permissions page reads is 200 without `form-builder`; frontend: vitest rendering `PermissionsPage` with definitions failing and asserting no "No directory definitions" text.
- **Lead repro (browser):** install a demo license whose features omit `form-builder`, sign in as an administrator, open `/admin/permissions`, then `/admin/analysis/new`.
- **Evidence:** read `PermissionsPage.tsx`, `AnalysisEditorPage.tsx`, `Layout.tsx`, `LicenseInterceptor`, `AdminDefinitionsController`, `LicenseModesTest`, README; ran `probe-permissions.tsx` (part A).
- **Lead verification:** Code read by the lead (`AdminDefinitionsController` carries `@RequiresFeature(FORM_BUILDER)`). Whether licenses without that feature are issued is not known.

#### P2-FEP-03: The audit export says "Exported N events" when the export was cut short

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap on the page; the server half (no signal for a scan that stopped early, and the audit record of the export) belongs to the audit/back-end slice; reported here because the page presents the file as complete.
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): the export hook returns `{count, limited, truncated}` read from the response headers, and the audit page keeps a warning on screen ("The exported file is not complete", with how to narrow the search) instead of a success notice that disappears. Tests: two cases in `audit.test.tsx`.
- **Category / Severity / Confidence:** Functional bug, compliance evidence / **Medium** / **Confirmed by code analysis** (conclusive: the header is never read; the second case sets no header at all).
- **Location:** `web/src/api/hooks.ts:584-589` (`downloadAuditExport`); `web/src/pages/admin/AuditPage.tsx:344-353` (`exportAs`); backend `web/AdminAuditController.java:120-130`, `audit/AuditSearch.java` (`matches`, `record Matches(events, truncated, limited)`).
- **What happens:** the export has two ways of being incomplete:
  1. more than `MAX_EXPORT = 100_000` events match: the newest 100,000 are written and the server sets `X-Audit-Limited: true`; the client ignores the header and toasts "Exported 100,000 events as CSV."
  2. the scan stopped at the max-scan limit or after the 20 s time budget (`Matches.truncated`): the server sets **no** header and its own `audit.exported` event records only `limited`, not `truncated`; the client toasts "Exported 1,234 events…".
  The on-screen search does tell the user (`data.truncated` → "This search stopped after reading the newest … events"); the export of the same filters does not.
- **Root cause:** `downloadAuditExport` returns only the count; the controller exposes `limited` only as a header and `truncated` not at all.
- **Impact:** an auditor exports "all sign-in failures since January", gets a file that silently stops at whatever 20 s of scanning reached, and has no way to tell from the UI, the file or the audit trail. It grows with the size of the audit log: the larger the history, the earlier the 20 s budget cuts a selective filter.
- **Code excerpt:**
  ```ts
  saveBlob(await res.blob(), `audit-${new Date().toISOString().slice(0, 10)}.${format}`);
  return Number(res.headers.get('X-Audit-Count') ?? 0);
  ```
  ```java
  response.setHeader("X-Audit-Count", String.valueOf(m.events().size()));
  if (m.limited()) response.setHeader("X-Audit-Limited", "true");
  ```
- **Recommended fix:** server: also send `X-Audit-Truncated: true` when `m.truncated()` and record `truncated` in the `audit.exported` event. Client: return `{ count, limited, truncated }` and use a warning toast: "Exported the newest 100,000 matching events; narrow the time range for the rest" / "The export stopped after 20 s of searching and may miss older events; narrow the time range".
- **Effort / Regression risk:** S / Low.
- **Regression test:** backend test with `budgetNanos` shortened (the field exists for tests) asserting the header; vitest for `downloadAuditExport` with the headers set.
- **Evidence:** read `AuditPage.tsx`, the hook, `AdminAuditController`, `AuditSearch`; grep of `docs/audit` for `X-Audit-Limited` found nothing.
- **Lead verification:** Code read by the lead (`downloadAuditExport` reads only `X-Audit-Count`; the controller sets `X-Audit-Limited` and nothing for a scan that stopped early).

#### P2-FEP-05: Add-grant keeps listing the previous directory's people after the subject directory is changed; picking one stores a grant for the same login in the other directory

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. First-pass gap (FE-05 class).
- **Status:** first-pass gap; same class as FE-05 (stale list under a newer question), in a place FE-05's fix did not reach.
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): `useSubjects` keeps the previous list on screen only while the typed text changes, not when the directory or the kind changes, and passes the abort signal; the page does not search before the list of directories has been read (and shows an error when it cannot be), and shows a failed search. Tests: three cases in `permissions.test.tsx`. The suggested server-side check was not added (see the deviation in the implementation log).
- **Category / Severity / Confidence:** Functional bug with an authorization consequence / **Medium** (multi-directory deployments only) / **Confirmed by probe**.
- **Location:** `web/src/pages/admin/PermissionsPage.tsx:34-50, 70, 117` (`AddGrant`); `web/src/api/hooks.ts:473-478` (`useSubjects`, `placeholderData: (prev) => prev`); backend `web/AdminPermissionsController.java:62` (`grant` does not look the subject up).
- **What happens:**
  1. Two LDAP directories, *Corporate* (primary) and *Partners*. The administrator types "smith" in Add grant; the list shows "John Smith (jsmith)" with DN `uid=jsmith,ou=people,dc=corp,…`.
  2. They change "Directory of the user or group" to *Partners*. `setPicked(null)` clears the choice, but the list still shows the Corporate results as placeholder data until the Partners search answers (slow directory: seconds).
  3. They click "John Smith (jsmith)" and "Grant access". The request is `{"subject":"jsmith","subjectLabel":"John Smith (jsmith)","directory":"partners"}`.
  The server stores it without checking that `jsmith` exists in `partners`; a user subject is matched by login within the grant's directory (`grant.subject().equalsIgnoreCase(user.username())`), so whoever is `jsmith` in Partners (in the probe: Jane Smith) gets the access, and the grant list shows it under John Smith's name.
  A second variant: until `useLdapDirectories()` has answered (or if it fails), `subjectDirectory` is `undefined`, so the search runs in the primary directory while the grant is saved for the definition's directory.
- **Root cause:** the list is rendered from `subjects.data` whatever question it answers (`placeholderData` keeps the previous answer), and nothing ties a result to the directory it came from.
- **Impact:** a grant for the wrong person, displayed under the right person's name. Needs two directories that share a login and a click within the response time of the second directory, so intermittent; the window grows with directory latency.
- **Code excerpt:**
  ```tsx
  const subjects = useSubjects(debounced, type, subjectDirectory);
  ...
  onChange={(e) => { setChosenDirectory(e.target.value); setPicked(null); }}
  ...
  {subjects.data?.map((s) => (<li key={s.type + s.id}><button type="button" onClick={() => setPicked(s)}>
  ```
- **Probe output:**
  ```
  B directory select = corp | listed: "John Smith (jsmith) uid=jsmith,ou=people,dc=corp,dc=example"
  B after choosing Partners (its search still running): select = partners | listed: "John Smith (jsmith) uid=jsmith,ou=people,dc=corp,dc=example"
  B POST /api/admin/grants {"definitionId":"def-staff","subjectType":"user","subject":"jsmith","subjectLabel":"John Smith (jsmith)","access":"read","directory":"partners"}
  ```
- **Recommended fix:** do not offer placeholder results: `const list = subjects.isPlaceholderData ? undefined : subjects.data` (show the spinner instead), or drop `placeholderData` for this hook; do not enable the search before the directory list has loaded; show `subjects.error` (it is never rendered today). Defence in depth on the server: `POST /api/admin/grants` should resolve the subject in the given directory and refuse an unknown one (back-end slice).
- **Effort / Regression risk:** S / Low.
- **Regression test:** vitest of `AddGrant` with two directories and a delayed second answer, asserting the first directory's rows are not clickable after the change (my probe B).
- **Evidence:** read `PermissionsPage.tsx`, `useSubjects`, `AdminPermissionsController`, `People` (subject id is the login), `PermissionService` matching; ran `probe-permissions.tsx` (part B).
- **Lead verification:** Code read by the lead (`useSubjects` keeps the previous answer as placeholder; `AdminPermissionsController.grant` does not look the subject up); the wrong grant is the reviewer's probe. Multi-directory deployments only.

#### P2-FEP-06: The form editor throws away the warnings the server returns on save, including the one that says self service has just been turned off

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap (`FormEditorPage.tsx` last changed 2026-11-25; the server check is from commit `88d2ab7`, whose message says "The form linter warns when a form makes a match attribute self-editable").
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): the form editor keeps what the server returned: a save with warnings is announced as such ("saved, with N warnings"), and the warnings the page did not already show are listed at the top ("Warnings from the last save"), also on the page a newly created form opens (there only for the form as that save left it: not after a reload or Back when it has been saved again since). Tests: four cases in `web/src/components/__tests__/form-editor.test.tsx`.
- **Category / Severity / Confidence:** Functional bug, lost safety warning / **Medium** / **Confirmed by code analysis** (conclusive: `r.warnings` is never read, and no file in `web/src` calls `/api/admin/forms/lint`).
- **Location:** `web/src/pages/admin/FormEditorPage.tsx:415-418` (`onSuccess`); backend `web/AdminFormsController.java:71, 162` (`lint`, `return new SaveResult(saved, lint.warnings())`), `schema/SelfMatchCheck.lintWarnings`, `service/EntryService.findSelf`.
- **What happens:**
  1. A definition finds a user's own entry by `mail` (self match by attribute).
  2. An administrator ticks "editable in self service" on the form's `mail` field and saves. The server saves and returns `warnings: ['"mail" is editable in self service, but "Staff" finds a user's own entry by it: a user could claim another entry, so self service there is refused until the field is not self-editable']`.
  3. The page shows only the toast `Form “…” saved`. The client-side lint panel cannot show this warning either: `lintForm(form, index)` knows nothing about definitions.
  4. From then on every user of that definition gets, on My profile, the refusal `Self service is turned off for "Staff": … Ask an administrator.` and nothing on the form or the definition page tells the administrator why.
- **Root cause:** the save handler ignores half of the response.
- **Impact:** self service silently disabled for every user of the definitions using the form, until someone connects the complaint to that tick box. Size: all users of those definitions.
- **Code excerpt:**
  ```tsx
  const onSuccess = (r: { form: FormDefinition; warnings: string[] }) => {
    toast.success(`Form “${r.form.name}” saved`);
    if (!existing) navigate(`/admin/forms/${r.form.id}`, { replace: true });
  };
  ```
- **Recommended fix:** keep `r.warnings` in state and render them in the existing lint panel after a save (and in a warning toast when not empty); better, call `POST /api/admin/forms/lint` (debounced) while editing so the warning appears before saving. The definition editor has the mirror case (choosing a self-editable attribute as the match attribute): `AdminDefinitionsController` save returns no warnings at all; worth the same check there (back-end slice).
- **Effort / Regression risk:** S / Low.
- **Regression test:** vitest: save answers `{ form, warnings: ['x'] }`; assert "x" is visible after saving. Lead repro: demo definition with self match by attribute; make that attribute self-editable in its form; save; open My profile as an ordinary user.
- **Evidence:** read `FormEditorPage.tsx`, `AdminFormsController`, `SelfMatchCheck`, `EntryService.findSelf`/`selfOverview`, `shared/src/schema.ts` `lintForm`; `git grep` for `forms/lint` in `web/src` (no hit).
- **Lead verification:** Code read by the lead (`FormEditorPage.tsx:415` ignores `r.warnings`; nothing in `web/src` calls `/api/admin/forms/lint`).

#### P2-GRP-03: One stored request that PostgreSQL rejects stops the upgraded release from starting; any user of the older release can plant it

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. New (Batch O).
- **Status:** new (Batch O, the request table).
- **Remediation:** **Fixed in Batch P2-A** (`fe8d667`): U+0000 is dropped from text written to the request table; a failed batch is imported one request at a time and what the table refuses is kept in the shared document `group-access-requests-not-imported`; a failed import no longer stops the start and is retried about once a minute; control characters in a reason or note answer 400, and the console's detail loses them.
- **Category / Severity / Confidence:** Reliability, upgrade safety (denial of service by a signed-in user) / **Medium** / Confirmed by probe 3 (`nul`, `nul-new`).
- **Location:** `groups/AccessRequests.java:543-553` (the `TableStore` constructor), `:588-610` (`importDocument`), `:652-664` (`insertAll`), `:613-633` (`importFile`), `:667-676` (`adopt`); input at `groups/GroupService.java:1327` and `:1547`.
- **What happens:**
  1. On a release up to v0.0.13 with the shared database, a signed-in user asks for access with a reason that holds U+0000 in the middle (a JSON `\u0000` in a crafted call; `trim()` only removes it at the ends, and nothing else filters it). The request is stored in the JSON document, where the escape is legal.
  2. On the upgrade to v0.0.14 or later, the constructor imports the document in one batch. PostgreSQL refuses the NUL in a `TEXT` column, the batch fails, and the exception leaves the constructor. The bean is not created and the application does not start. This repeats on every start, until someone edits `dsp_document` by hand.
  3. With the Helm chart's `Recreate` strategy (used when a ReadWriteOnce volume is mounted) that is an outage. With a rolling update the new pods crash-loop while the old ones keep serving.
- **Related effects of the same cause:**
  - During a rolling upgrade, if an older replica writes such a document after the new one started, `adopt()` fails and logs a warning at most every `DSP_CONFIG_REFRESH` (2 s), for ever; requests recorded on the older replica never reach the table; the next restart fails as above.
  - `importFile()` (an installation that ran alone) catches the error, so the start succeeds, but none of the file's requests are imported and every start logs the error again.
  - At HEAD with the table, a reason or an approver's note with U+0000 answers 500 (probe `nul-new`). The console's `detail` text goes into `note` the same way (`mirror`), where it would abort the refresh run.
- **Root cause:** the import has no per-row isolation, runs in a bean constructor, and the text accepted from users was never restricted to what both stores can hold.
- **Code excerpt:**
  ```java
  TableStore(Path file, JsonMapper mapper, Cluster cluster) {
    ...
    importDocument();
    importFile();
  }
  ```
  ```java
  int added = 0;
  for (int n : jdbc.batchUpdate(INSERT + " ON CONFLICT DO NOTHING", rows)) added += Math.max(n, 0);
  return added;
  ```
- **Recommended fix:**
  1. In `values(Request)`, remove U+0000 from every text value (or replace it), so no stored request can fail the insert.
  2. If the batch still fails, insert row by row, skip and log the id of a row the database refuses, and still delete the document.
  3. Catch a failed `importDocument()` in the constructor (log an error, leave the document), so the portal starts; give `adopt()` a back-off after a failure.
  4. Reject control characters other than tab and line breaks in `reason` and `note` (400), and strip them from the console's `detail`.
- **Effort / Regression risk:** S / Low.
- **Regression test:** the `nul` case of probe 3 as a test: a document with one good and one poisoned request; the store must start, import the good one, and report the other. A request with `\u0000` in its reason must answer 400, with both stores.
- **Evidence:** probe 3; `git show 5792c26` (the older release took the reason the same way); the table arrived with v0.0.14 (`48a0b85`).
- **Lead verification:** The lead re-ran the probe on a fresh database: the store's constructor threw (`invalid byte sequence for encoding "UTF8": 0x00`), nothing was imported, and a new request with U+0000 in its reason threw the same. No other table takes raw user text (audit lines, documents and webhook payloads are JSON text; the sign-in throttle key is hashed).

#### P2-GRP-04: A list of governed groups asks the console about only 16 of them per call, even when the console is fast, so most groups show no "Request access" on first view

- **Classification (lead):** severity **Medium**, confidence **Confirmed**, effort S. Fix incomplete (GRP-01).
- **Status:** fix incomplete for GRP-01. The Batch D note says a group "the console hasn't answered for within 1.5 s shows as not requestable"; in fact most groups are never asked.
- **Remediation:** **Fixed in Batch P2-E** (`7cdfada`, `6dfe9d8` and `3d871d8`): a list's lookups wait for their turn instead of being skipped: `GovernanceClient.permit(deadline)` waits for one of the 16 permits until the list's budget (1.5 s) ends. Measured in the test: 100 lookups of a console that answers each in 20 ms are all answered in about 0.43 s (16 of 100 before, the rest on later views). Tests: `GovernanceClientTest.aListOfAHundredGroupsAsksAboutThemAllWithinItsBudget`, `.aListWaitingForItsTurnStillEndsWithinItsBudget`.
- **Category / Severity / Confidence:** Functional bug / **Medium** (governed directories only) / Confirmed by probe 2.
- **Location:** `groups/GovernanceClient.java:336` (`start`), called from `lookupAll` (`:305-331`); used by `GroupService.list` with up to 100 groups a definition.
- **What happens:** `lookupAll` calls `start()` for every uncached group in a tight loop. `start()` uses a non-blocking `tryAcquire()` on a semaphore of 16 shared by the whole instance, so only the first 16 lookups (a few more if answers return within the loop) are sent. The rest return null and are shown as not requestable. Each further search adds about 16. Answers are cached for 5 minutes, then it starts again. Concurrent users share the same 16 permits.
- **Impact:** with a healthy console at 30 ms, a user sees the button on 16 of 100 groups, then 32, and needs 7 searches to see them all (probe 2). The group's own page is right (it asks for one group), so the list and the page disagree.
- **Code excerpt:**
  ```java
  CompletableFuture<Lookup> running = pending.get(key);
  if (running != null) return running;
  if (!inFlight.tryAcquire()) return null;
  ```
- **Recommended fix:** wait for a permit within the budget instead of giving up: compute a deadline at the start of `lookupAll`, and in the loop use `inFlight.tryAcquire(remaining, NANOSECONDS)`; stop starting lookups when the budget is spent. At 30 ms and 16 permits, 100 lookups need about 200 ms. Better still, queue the lookups that did not fit so they are cached for the next search.
- **Effort / Regression risk:** S / Low (the call still returns within the budget).
- **Regression test:** probe 2 as a test: a stub with 20 ms latency and 100 requestable groups; the first `lookupAll` with a 1.5 s budget must return 100.
- **Evidence:** probe 2.
- **Lead verification:** The lead re-ran the probe with a 30 ms console: 16, 32, 48, 64, 80, 96, 100 of 100 groups offered on searches 1 to 7.

#### P2-JOB-03: Every quick metrics request leaves a finished job behind, and the 500-job cap evicts the oldest finished job of any user

- **Classification (lead):** severity **Medium**, confidence **Confirmed (reviewer's run)**, effort S. First-pass gap.
- **Status:** first-pass gap (the cap is older than `5792c26`; JOB-02 dealt with the size of results, not with whose results the cap removes).
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): a job answered within its request (a quick chart) is kept only while the same request can reuse it (its reuse window, at least a minute), not for the retention time; a job that moved to the background keeps the retention. When the server holds its most jobs it drops finished foreground jobs first (oldest first), then the oldest finished background job of the owner who holds the most. The reuse key a job keeps is the SHA-256 of the request (64 characters) instead of the request text. Tests: `JobRetentionTest` (5, among them the plan's case: 520 quick requests at the default cap leave another user's result readable), `JobHousekeepingTest`.
- **Category / Severity / Confidence:** reliability, and bounded memory waste / **Medium** / **Confirmed**, by a probe on `JobService` with default settings and end to end.
- **Location:** `jobs/JobService.java:438-445` (`housekeeping`), `:177-205` (`runOrWait` keeps the job it started), `web/MetricsController.java:83-85` (`compute`).
- **What happens:**
  1. Each call of `/api/metrics/summary`, `/overview/{id}`, `/dashboards/{id}/results` or `/evaluate` that is not a reuse within 60 s creates a job. When it finishes within the 2 s wait, the job stays in `jobs`, with its result and its reuse key, for 24 hours.
  2. Once more than 500 jobs are kept, the oldest finished ones are removed, whoever owns them.
  3. So 500 quick requests, from one user or from everyone together, remove every older finished job: an administrator's unsaved analysis result that took minutes to compute, and background results other users have not opened yet. Their "ready" entry disappears from the job list and the result answers 404.
- **Root cause:** foreground jobs are kept for the full retention although only the 60 s reuse window needs them, and the cap is global and ordered by age alone.
- **Impact, and how it grows:**
  - File mode (one instance): results are lost. A non-admin can do it on purpose in seconds (520 sequential `curl` requests took 9 s), and needs no readable directory: a request whose charts are all refused still makes a finished job. In a busy deployment it happens without intent: 500 dashboard and overview views a day cut the documented 24-hour retention of everyone's results to "the last 500 requests".
  - Shared mode: by reading, an evicted background job is still served from `dsp_job`, so results survive, but each findings page of an unsaved analysis then re-reads and re-parses the whole stored result (the first pass recorded that as accepted for jobs of *other* replicas; after eviction it applies to the replica's own). Not run.
  - Memory: the reuse key is the whole request as text. The largest valid request gives a key of 168,507 characters (measured), so one user can pin about 80 MB of keys, plus results, for 24 hours.
- **Code excerpt** (`JobService.java:438-445`):
  ```java
    if (jobs.size() <= maxJobs) return unshare;
    List<Job> finished = jobs.values().stream().filter(j -> j.status().finished()).sorted(Comparator.comparing(Job::finishedAt)).toList();
    for (Job j : finished) {
      if (jobs.size() <= maxJobs) break;
      jobs.remove(j.id);
      // JOB-05: its last written revision is not needed any more.
      if (mirror != null) mirror.forget(j.id);
    }
  ```
- **Recommended fix:**
  1. Drop a job that finished in the foreground once its reuse window (`reuseFor`) has passed; keep only background jobs for the retention time.
  2. When the cap is reached, evict foreground jobs first, then the requesting user's own oldest jobs, and other users' background results last. A per-user cap on finished jobs (for example 50) does the same more simply.
  3. Keep a SHA-256 of the reuse key instead of the text.
- **Effort / regression risk:** S / Low.
- **Regression test:** `JobQueueTest`: user A's finished background job survives 600 foreground jobs of user B (today it does not: `ProbeEviction 520`); a foreground job is gone after its reuse window; the kept key is 64 characters.
- **Evidence:**
  - `ProbeEviction` (default `PortalProperties`): after 400 quick jobs by another user the administrator's finished job is still there; after 520, `admin's job list now: 0` and `ApiException: Job not found (finished jobs are kept for a while)`.
  - Session 2: the admin's unsaved analysis finished; `GET /api/admin/analysis/results/{job}/findings` answered 200. A non-administrator then sent 520 count charts (all 200). The same findings request answered 404, and both users' job lists were empty, including that user's own two background results.
- **Lead verification:** Not re-run by the lead; the reviewer's probe and end-to-end run (520 quick requests in 9 s removed another user's finished result) are accepted. The lead confirmed while testing that every `/api/metrics/evaluate` answer leaves a finished job in the list.

#### P2-JOB-04: A comparison of sources larger than the scan limit reports the entries it did not read as "missing from a source"

- **Classification (lead):** severity **Medium**, confidence **Confirmed (reviewer's run)**, effort M. First-pass gap.
- **Status:** first-pass gap (code older than `5792c26`).
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): `AnalysisService` remembers per source whether its scan was cut at the limit; a key that was not found in such a source is counted as `unchecked` (new field of the comparison summary) and its cell is "not checked", not "missing". The result's warnings, the saved analysis's last-run line, the CSV and the page (a "Not checked" figure) say so. Tests: `ScanLimitTest` (5, with P2-JOB-06), `compare-results.test.tsx` (2).
- **Category / Severity / Confidence:** functional correctness (misleading findings) / **Medium** / **Confirmed**, end to end with the scan limit set to 5.
- **Location:** `analysis/AnalysisService.java:284-300` (each source is read up to `maxEntries`), `:338-341` (a key absent from a source counts as missing), `:142-143` (a comparison result carries no warnings).
- **What happens:**
  1. Each source is scanned up to `METRICS_MAX_ENTRIES` (100,000) entries, in whatever order the directory returns them.
  2. A key read from source A whose entry in source B lies beyond B's limit is not found in B.
  3. It is counted in `partial` and `onlyIn`, listed as a finding with status "missing", exported in the CSV, and summed into the saved analysis's stored summary ("… N missing from a source").
  4. The result's `warnings` are null. The page shows one line, "Some sources were larger than the scan limit; results cover the entries read", which does not say that the "missing" findings may be wrong. The CSV and the stored summary say nothing.
- **Root cause:** "not among the entries read" is treated as "not in the source" even when the source was cut short.
- **Impact, and how it grows:** only for sources above the limit; there the number of false findings grows with the part of each source the other one's first 100,000 entries do not cover, up to 100,000 per source. An administrator acting on the list (for example, removing accounts "missing" from the HR source) would act on wrong data.
- **Code excerpt** (`AnalysisService.java:338-341`):
  ```java
      if (count < n) {
        partial++;
        if (count == 1) onlyIn[last]++;
        status = "missing";
  ```
- **Recommended fix:** when a source is truncated, do not report a key as missing from it on the strength of the scan. Either look those keys up directly in the truncated source (one filtered search per batch of keys, as `findByDn` batches DNs), or report them under a separate status "not checked: the source was larger than the scan limit" that is left out of `partial`. In both cases put a warning in the result, so the CSV and the stored summary carry it.
- **Effort / regression risk:** M / Low.
- **Regression test:** `AnalysisTest`: two sources holding the same 8 keys, limit 5. Expect no "missing" finding, and a warning naming the truncated sources. Today: 4 false findings.
- **Evidence:** session 3 (`--portal.metrics.max-entries=5`): the demo definitions Staff (8 people) and White Pages, compared by `uid`. Result: `summary: {'keys': 8, 'inAll': 4, 'identical': 4, 'different': 0, 'partial': 4, 'onlyIn': [2, 2], 'duplicates': 0}`, both sources `truncated: True`, `warnings: None`. Every one of those people is in both directories.
- **Lead verification:** Not re-run by the lead; accepted on the reviewer's end-to-end run with the scan limit lowered to 5.

#### P2-AUD-06: Retention deleting rows while the integrity check walks the shared store gives a false "Broken" alert

- **Classification (lead):** severity **Low**, confidence **Confirmed (reviewer's probe)**, effort S. Fix incomplete (AUD-10), shared database only.
- **Status:** fix incomplete for AUD-10 in shared-database mode (the concurrent-append case is fixed; the concurrent-prune case
  is handled for the first row only), exposed further by AUD-15's chunked deletes.
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): `AuditStore.verify` takes a gap at the start of what it walks for the new anchor when retention deleted those events during the walk (the pruned marker is read again), instead of reporting a broken chain; `JdbcAuditStore` walks in pages and re-anchors the same way. Test: `SharedAuditVerifyTest` (3, PostgreSQL).
- **Category / Severity / Confidence:** Functional correctness (false security alert) / **Low** (needs the daily prune and a check
  to overlap) / **Confirmed** by probe (`ProbeVerifyPrune`, prune forced between two pages).
- **Location:** `audit/AuditStore.java:242-245` and `:265-268` (`verify`); `audit/JdbcAuditStore.java:396-405` (`scanOldestFirst`,
  one query per 1,000 rows, no snapshot), `:428-433` (`prune`: marker first, then one transaction per 10,000 rows).
- **What happens:** `verify()` has read rows 1–1,000. The 03:17 retention run (any replica) records "pruned through 2,500" and
  deletes rows 1–2,500. The next page starts at 2,501: `verify()` reports `Broken at seq 1001: events 1001 to 2500 are missing`,
  the controller records `audit.verified` as a failure with severity alert, and the forwarders send it to the SIEM. The next check
  is intact. The file store cannot do this (the check holds the read lock; the swap needs the write lock).
- **Root cause:** the walk is not a snapshot, and only the anchor row re-reads the pruned-through marker ("retention may have
  pruned meanwhile: judge by what it records now" at `:232-233`); a gap after the first row does not.
- **Impact:** a false tamper alert; likelier with a scripted nightly check, a long history (the walk takes seconds to minutes) and
  the first prune after retention is switched on (many chunks).
- **Code excerpt** (`AuditStore.java`):
  ```java
      } else if (s.seq() != last[0] + 1) {
        broken[0] = last[0] + 1;
        problem[0] = s.seq() <= last[0] ? "seq " + s.seq() + " is out of order" : "events " + (last[0] + 1) + " to " + (s.seq() - 1) + " are missing";
        return false;
  ```
- **Recommended fix:** in `JdbcAuditStore`, run `verify()` inside one read-only `REPEATABLE READ` transaction (one snapshot for
  all pages and for the marker). Or, store-independent: on a gap, re-read `prunedThrough()`; if it covers `s.seq() - 1`, treat
  this row as a new anchor (`anchorProblem(now, s.seq(), prev)`) instead of reporting; same for the "chain ends at" check.
- **Effort / Regression risk:** S / Low.
- **Regression test:** the probe as a test in `SharedAuditAppendTest`'s style: a store whose `scanOldestFirst` triggers `prune`
  after the first page must still verify intact, and a row really deleted by hand must still be reported.
- **Evidence:** probe output above; code read.
- **Lead verification:** Not re-run by the lead.

#### P2-AUD-07: One audit append made on an interrupted thread leaves the file store failing every later append until a restart

- **Classification (lead):** severity **Low**, confidence **Confirmed (reviewer's probe) for the mechanism**, effort S. Regression (Batch M).
- **Status:** regression introduced by the AUD-09 fix (commit `dbeb315`, the persistent channel); before it each append opened and
  closed the file.
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): `FileAuditStore` appends on an interrupted thread without closing the channel for everyone: the interrupt flag is cleared for the write and set again after it, and a channel that an interrupt did close (it arrived during the write itself) is reopened for the next append. In that last case the lines other writers had written and not yet synced fail with the interrupted one and are cut from the file, as after a failed sync; otherwise only the interrupted event can fail. Test: `FileAuditStoreFailureTest` (three of its five cases).
- **Category / Severity / Confidence:** Reliability / **Low** as demonstrated (see triggers) / mechanism **Confirmed** by probe
  (`ProbeInterrupt`); triggers by code analysis.
- **Location:** `audit/FileAuditStore.java:264-275` (`write`: the failure path keeps `channel`), `:299-300` (`isOpen` does not ask
  whether the channel is still open); `:330-373` (`awaitSynced`: the group sync, `sync(ch)` at `:357`, runs on a caller's thread).
- **What happens:** `FileChannel` operations on a thread whose interrupt flag is set close the channel
  (`ClosedByInterruptException`). `write()` catches the failure but keeps the closed channel; `isOpen(file)` still answers true, so
  every later append calls `channel.size()` on the closed channel and fails with `ClosedChannelException`. In the probe, after one
  interrupted append the next three failed. Recovery is only a restart, the first event of a new month, or a retention run that
  removes something. `writable()` (directory and free space) stays true, so readiness stays up while every must-audit
  request gets 503. If the interrupt lands between the write and the group sync instead, the sync fails and every event waiting
  on it fails with it (by code reading; that path does recover).
- **Triggers found:** only on shutdown paths, by code reading: `AuditForwarder.stop()` interrupts a delivery thread that may be
  about to record `audit.delivery-failed`; `WebhookService.stop()` interrupts its senders (`shutdownNow()`), and a sender whose
  delivery thereby fails for the last time records `webhook.delivery-failed`; request threads still running when the web server
  stops are interrupted by the servlet container (its usual behaviour; not run here). The effect there is that events of the
  shutdown (`system.stopped`, the closing access-denial counts, operations still in flight) may not be stored. I found no
  interrupt source in steady state in this slice; a future one (any `Future.cancel(true)` around audited work) would take the
  audit trail down on a healthy disk, which is why it is worth the small fix.
- **Root cause:** the channel is now kept open across appends, and a channel closed by an interrupt is never dropped or reopened.
- **Impact:** as demonstrated, lost events at shutdown. If any interrupt reaches an appending thread while the process keeps
  running: every audited action fails until someone restarts the instance, with a healthy readiness probe.
- **Code excerpt** (`FileAuditStore.java`):
  ```java
        before = channel.size();
        writeLine(file, line + "\n");
        end = channel.size();
      } catch (IOException | RuntimeException e) {
        lastWriteFailure = Instant.now();
        if (before >= 0) truncate(file, before);
        throw e instanceof IOException io ? io : new IOException(e.getMessage(), e);
  ```
  ```java
    if (channel == null || !file.equals(channelFile)) return false;
  ```
- **Recommended fix:** in the catch, `if (channel != null && !channel.isOpen()) closeChannel();` and add `channel.isOpen()` to
  `isOpen(file)`. Better, also take the interrupt flag off the thread around the channel calls in `write()` and around `sync(ch)`
  (`boolean was = Thread.interrupted(); try { … } finally { if (was) Thread.currentThread().interrupt(); }`), so an interrupted
  caller's event is still stored and cannot fail other writers' sync. Consider reporting `lastWriteFailure` in the readiness
  detail: nothing reads it today.
- **Effort / Regression risk:** S / Low.
- **Regression test:** `ProbeInterrupt` as a unit test: append on a thread with `Thread.currentThread().interrupt()`, then an
  ordinary append must be stored and `verify()` intact.
- **Evidence:** probe output above; `git show 5792c26:…/FileAuditStore.java` (per-append `FileChannel.open`); `git log -S`.
- **Lead verification:** Not re-run by the lead.

#### P2-AUD-09: The integrity check crashes instead of reporting "Broken" on a short forged line

- **Classification (lead):** severity **Low**, confidence **Confirmed (reviewer's probe)**, effort S. First-pass gap.
- **Status:** first-pass gap (the line is older than `5792c26`).
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): a stored line must end in its `prevHash` field to be accepted by the check: a line cut short or forged without one is reported as the first broken sequence number instead of raising an error inside the check. `AdminAuditController.verify` audits a check that could not finish (`audit.verified`, failed) and passes the error on. Test: `AuditChainTest.aForgedLineWithoutAPrevHashIsReportedAsBroken`.
- **Category / Severity / Confidence:** Functional correctness (tamper detection) / **Low** / **Confirmed** by probe (`ProbeVerifyShort`).
- **Location:** `audit/AuditStore.java:218-219` (`verify`), `:176-185` (`parse`), `audit/AuditJson.bodyOf`.
- **What happens:** someone with write access to the store replaces a line with
  `{"schema":"ens-audit/1","seq":2,"x":1,"hash":"<64 hex>"}`. `parse()` accepts it (prefix, hash suffix, a `seq`), its body is 38
  characters, and `body.substring(body.length() - 66, …)` throws `StringIndexOutOfBoundsException`. `POST /api/admin/audit/verify`
  answers 500 and no `audit.verified` failure (severity alert) is recorded or forwarded: the tampering produces an error page
  instead of the alert. The same holds for any accepted line whose body does not end in `"prevHash":"<64 hex>"}`, which is then
  compared as garbage rather than reported as malformed.
- **Root cause:** `verify()` assumes the tail layout that `parse()` does not check.
- **Impact:** the one check meant to reveal an edited store fails closed to an error instead of an alert; an administrator sees
  "request failed", the SIEM sees nothing. Needs write access to the audit files or table, which is what the check is for.
- **Code excerpt** (`AuditStore.java`):
  ```java
      String body = AuditJson.bodyOf(s.line());
      String prev = body.substring(body.length() - 66, body.length() - 2);
  ```
- **Recommended fix:** before the `substring`: if the body is shorter than 79 characters or
  `!body.startsWith(",\"prevHash\":\"", body.length() - 79)` (13 characters of key, 64 of hash, `"}`), set
  `broken = s.seq()`, `problem = "the event has no prevHash"` and stop. Wrap the controller call so any exception from `verify()`
  is recorded as a failed `audit.verified`.
- **Effort / Regression risk:** S / Low.
- **Regression test:** the probe as a test in `AuditChainTest`: `verify()` returns `intact=false, brokenSeq=2`.
- **Evidence:** probe: `verify threw java.lang.StringIndexOutOfBoundsException: Range [-28, 36) out of bounds for length 38`.
- **Lead verification:** Not re-run by the lead.

#### P2-AUD-10: When the cut after a failed sync also fails, the file store reuses the sequence number and the chain is broken for good

- **Classification (lead):** severity **Low**, confidence **Confirmed (reviewer's probe with injected failures)**, effort S. New (Batch M).
- **Status:** new, in Batch M code (the failed-sync handling of the AUD-09 fix).
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): when the sync of an append fails, the store cuts the line off the file as before; if that cut fails too, the store now remembers it (`uncut`) and refuses every append until the cut works, so no event is written after a half-written line and no sequence number is used twice. Test: `FileAuditStoreFailureTest.whenTheCutAfterAFailedSyncFailsTooNothingIsAppendedUntilItWorks`.
- **Category / Severity / Confidence:** Durability, data integrity / **Low** (needs two storage failures in a row, then recovery) /
  **Confirmed** by probe with injected failures (`ProbeForkedChain`: a `sync` override that fails once, and the append-only file
  attribute to make the cut fail).
- **Location:** `audit/FileAuditStore.java:401-414` (`syncFailed`), `:463-473` (`truncate`: logs a warning and returns), `:316`
  (`open`: `durableSize = channel.size()`).
- **What happens:** a sync fails (transient I/O error on network storage). The store resets its head to the last synced event and
  tries to cut the unsynced lines off; the cut fails too and is only logged (while the error line above it says the events "are
  removed"). Storage recovers. The next append reopens the file, takes its current size (unsynced lines included) as the durable
  size, and writes the next event with the seq the failed one had. Probe: file holds seqs `1 2 3 4 4`, the first `4` being an
  event whose caller was told it was not stored; `verify()` says "seq 4 is out of order" before and after a restart; searches show
  both events. There is no repair path short of editing the file.
- **Root cause:** the failed cut is not remembered; `open()` trusts the file length.
- **Impact:** a permanently "Broken" chain after a storage incident, and an event in the trail that its caller was told had
  failed (the action behind it was refused or rolled back). Only on storage that can fail a sync and then recover.
- **Code excerpt** (`FileAuditStore.java`: `syncFailed`, `truncate`, `open`):
  ```java
    Path file = channelFile;
    closeChannel();
    if (file != null) truncate(file, durableSize);
  …
    } catch (IOException | RuntimeException e) {
      log.warn("Could not remove the partial line a failed append left in {}: {}", file, e.getMessage());
  …
      durableSize = channel.size();
  ```
- **Recommended fix:** make `truncate` return whether it succeeded; when it did not, remember the size to cut to and have `open()`
  retry the cut and refuse the append (`IOException`) until it succeeds, instead of taking `channel.size()`. Correct the log text.
- **Effort / Regression risk:** S / Low.
- **Regression test:** `ProbeForkedChain` as a test where the platform has `chattr` (or with `truncate` made an overridable
  package-private method as `sync` is): after the double failure the next append fails, and once the cut works the chain verifies.
- **Evidence:** probe output above.
- **Lead verification:** Not re-run by the lead.

#### P2-AUD-11: The stdout and file outputs always show "delivered up to the head, backlog 0", even after lines were dropped

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort S. New (Batch M).
- **Status:** new (Batch M's emitter; a consequence the documents do not state. The drop itself is a recorded trade-off).
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): `AuditEmitter` records when a line was last dropped and how many wait, and its thread survives an `Error` thrown by an output; `AuditLog.outputQueue()` exposes that; the delivery status rows for stdout and the file show the waiting lines as `backlog`, the number dropped as `dropped` (new field) and a `lastError` text with the time of the last drop; the readiness detail of `auditLog` carries `outputDropped` and a warning while staying up. Tests: `AuditGroupCommitTest` (two new cases), `AuditHealthTest`, assertions in `AuditLogTest`.
- **Category / Severity / Confidence:** Observability / **Low** / High confidence (code analysis, not run).
- **Location:** `audit/AuditDelivery.java:129-132` (`status`); `audit/AuditEmitter.java:47-64` (`submit`), `:82-98` (`run`).
- **What happens:** when the emitter's 10,000-line queue is full, lines are dropped; the drop is counted
  (`ens.audit.output.dropped`) and logged at most once a minute, which answers "is it counted" with yes. But the admin status page
  builds the two rows from the store head (`lastDeliveredSeq = head`, backlog `0L`), so a deployment whose SIEM collects stdout
  shows a healthy output while events never reached it; `dropped()` is not shown. Separately, `run()` catches only
  `RuntimeException`: an `Error` from the appender ends the thread; from then on the queue fills and every line is dropped. That
  is logged by `submit` (so not silent), but nothing restarts the worker and `flush()` at shutdown waits out its timeout.
- **Root cause:** the status rows were written when stdout and the file were written inline with the append and could not lag.
- **Impact:** where stdout or the file is the only path to the SIEM, lost lines are visible only to someone watching the
  application log or that one metric.
- **Code excerpt** (`AuditDelivery.java`, then `AuditEmitter.java`):
  ```java
    out.add(new OutputStatus("stdout", outputs.stdoutEnabled(), false, "ens.audit logger", outputs.stdoutEnabled() ? head : null,
        null, outputs.stdoutEnabled() ? 0L : null, null, null, null));
  ```
  ```java
      try {
        sink.accept(line);
      } catch (RuntimeException e) {
        log.error("Could not write an audit event to the outputs: {}", e.getMessage());
      } finally {
        written.incrementAndGet();
      }
  ```
- **Recommended fix:** add the dropped count (and the queue depth) to the two status rows and to the readiness detail as a
  warning; in `run()` catch `Throwable`, log it, and continue (or restart the thread from `submit` when it is not alive).
- **Effort / Regression risk:** S / Low.
- **Regression test:** emitter with capacity 1 and a blocked sink: status shows dropped > 0; a sink throwing `AssertionError` once
  does not stop later lines.
- **Evidence:** code read.
- **Lead verification:** Not run.

#### P2-CLU-04: The leader never checks that it still holds the lock; behind a transaction-mode pooler two replicas lead, and the README says nothing about poolers

- **Classification (lead):** severity **Low**, confidence **Potential**, effort S. First-pass gap.
- **Status:** first-pass gap (the advisory-lock election predates `5792c26`; Batch J moved it to its own connection and
  listed PgBouncer under "not verified", mentioning only the session settings)
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): the leader's check asks, in one statement, which database session it is talking to and whether that session holds the leadership lock; when it does not, the replica logs an error that says why (a pooler in transaction mode is named when the session changed) and steps down (`ClusterLeader`). The README says `DSP_DATABASE_URL` must be a direct connection or a pooler in session mode. Test: `DatabaseTimeoutsTest.aLeaderWhoseSessionLostTheLockStepsDown` (PostgreSQL; fails with the check switched off). Not done: a replica that stepped down is not kept from trying again, so behind such a pooler it leads and steps down in turns, with the error each time. **Not run behind a real pooler.**
- **Category / Severity / Confidence:** Reliability, deployment compatibility / **Low** / **Potential**: no pooler was
  available to test with; the PostgreSQL behaviour it rests on is shown by probe 2
- **Location:** `cluster/ClusterLeader.java:111-140` (`check`), `cluster/DatabaseConnections.java:113-130` (`open` uses
  `DSP_DATABASE_URL` as given), `cluster/SharedDatabase.java:80-81` (`connectionInitSql` with session-level `set_config`)
- **What happens:** `DSP_DATABASE_URL` points at PgBouncer, a managed pooler endpoint or another transaction-mode pooler
  (a common default connection string of managed PostgreSQL offerings).
  1. Replica A's `pg_try_advisory_lock` runs on some server connection S1, which goes back to the pooler with the
     session-level lock still held. A is leader.
  2. Replica B's attempt lands either on another server connection (false, as intended) or on S1: session advisory locks
     are re-entrant within one backend, so it returns **true** and B is leader too. Or the pooler closes S1
     (`server_lifetime`, a restart): the lock is gone, B acquires it, and A does not notice, because once `leader` is
     true `check()` only asks `connection.isValid(3)`, which the pooler answers.
  3. Both replicas run the audit forwarders: every audit event is sent to Splunk/syslog twice, indefinitely, and both
     write the forwarders' cursor document.
  Also behind such a pooler: the pool's `set_config(…, false)` settings (`statement_timeout`, keepalives) stay on
  whatever server connection ran them (noted in `REMEDIATION_PLAN.md`, not in the README), and pgjdbc's server-side
  prepared statements (default `prepareThreshold=5`) need a pooler that supports them or `prepareThreshold=0`.
  Without a pooler the same blind spot matters only if the lock is lost while the session lives, which I found no way to do.
- **Root cause:** leadership is inferred from "my connection is alive", not from "my session holds the lock".
- **Code excerpt** (`ClusterLeader.check`):
  ```java
  if (leader) {
    if (connection == null || !connection.isValid(3)) {
      log.warn("Lost the connection holding cluster leadership; {} steps down", replicaId);
      closeConnection();
      changed(false);
    }
    return;
  }
  ```
- **Recommended fix:** when leader, verify ownership instead of `isValid`:
  `SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND pid = pg_backend_pid() AND granted` joined on the key
  (or simply run `pg_try_advisory_lock` again followed by one `pg_advisory_unlock` and compare `pg_backend_pid()` with
  the pid remembered at acquisition; a changed pid means a pooler). Refuse to lead, with an ERROR naming the cause, when
  the backend pid changes between two statements. State in the README (High availability) that `DSP_DATABASE_URL` must
  be a direct or session-mode connection, or move the election to a lease row timed by the database, as ShedLock does.
- **Effort / regression risk:** S / Low
- **Regression test:** a unit test with a `Connection` stub whose "backend" changes between calls; an integration run
  against PgBouncer in transaction mode with two replicas, asserting exactly one `is now the cluster leader` line.
- **Evidence:** probe 2: `backend B takes lock: false`, `a second 'replica' whose statement lands on backend A
  (transaction-mode pooler): true`, `after backend A lost the lock …: A.isValid(3)=true`, `backend B takes lock now: true`.
  `grep -ri pgbouncer` finds two lines, both in `docs/audit`, none in the README.
- **Lead verification:** No pooler was available; rests on PostgreSQL's lock semantics shown by the reviewer's probe.

#### P2-CLU-05: A webhook whose host no longer resolves, or now resolves to a refused address, cannot be disabled or edited, only deleted

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap, sharpened by HOOK-05.
- **Status:** first-pass gap, sharpened by HOOK-05 (the save-time lookup now also has a 5 s limit that can fail)
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): the host of a webhook is checked when the webhook is created, enabled or given another address, not on every change: one whose host no longer resolves, or now resolves to a refused address, can be switched off or deleted (`AdminWebhooksController`). Test: `WebhooksTest.aWebhookWhoseHostNoLongerResolvesCanStillBeSwitchedOff` (before the batch: 400).
- **Category / Severity / Confidence:** Functional, operability / **Low** / **Confirmed** by code analysis (not run)
- **Location:** `webhooks/AdminWebhooksController.java:124-145` (`update`), `:74-100` (`validate`, the lookup on line 81);
  the web UI's only update call is the full `PUT` (`web/src/api/hooks.ts`, around line 939)
- **What happens:** the receiver was decommissioned and its DNS name removed (or the name server is slow, or the name
  now points at a private address). The administrator opens the webhook and switches "enabled" off. `update` calls
  `validate(body)` first, which resolves the URL in the request whether or not it changed and whatever `enabled` says,
  and answers 400 with the lookup's message under `url`. The webhook stays enabled and keeps collecting deliveries; this
  is exactly the situation of P2-CLU-01 and P2-CLU-02. Deleting works, but loses the delivery log and the secret.
- **Code excerpt:**
  ```java
  Webhooks.Webhook before = find(id);
  Valid v = validate(body);
  ```
  ```java
  URI uri = UrlGuard.parse(url);
  // Bounded, so a name server that never answers doesn't hold the request (HOOK-05).
  service.guard().resolve(uri, SAVE_LOOKUP_TIMEOUT);
  ```
- **Recommended fix:** in `update`, resolve only when the URL changed or the webhook is being (or staying) enabled; always
  run the syntactic `UrlGuard.parse`. Every delivery checks the address again anyway.
- **Effort / regression risk:** S / Low
- **Regression test:** `WebhooksTest`: create a webhook for an allowed host, make the resolver refuse that host, `PUT` the
  same body with `enabled:false`, expect 200 and the pending deliveries cancelled.
- **Evidence:** the code cited; no test covers a disable with an unresolvable host.
- **Lead verification:** Code analysis by the reviewer; not run.

#### P2-CLU-06: A license upload that fails after the license was stored answers 500 and leaves no audit event

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort S. New (Batches I and L).
- **Status:** new (the controller was reworked in Batches I and L)
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): a license upload that fails after the license was stored is audited (`license.installed`, failure, with the reason) and answered with a message that says the stored license may already be the new one, instead of an unexplained 500 (the status is still 500; the body now explains it) (`LicenseController`). Test: `LicenseModesTest`, `theFailureIsAnsweredAndAudited` (fails before the batch).
- **Category / Severity / Confidence:** Audit completeness, error handling / **Low** / **High confidence** (code analysis; I
  did not provoke the I/O error)
- **Location:** `web/LicenseController.java:97-141` (`install`, the `catch` clauses on lines 108-116);
  `com/enssolutions/license/LicenseManager.java:212-238` (`install`, `write`), `:466-491` (`highestRevision`, `remember`)
- **What happens:** `LicenseManager.write` stores the license (`store.writeLicense(fileText)`) and then evaluates it,
  which reads and raises the highest revision seen. If that second step fails (file store: the revisions file cannot be
  read or written, e.g. a full disk; database store: the first use while the database drops, when there is no last known
  value) the manager throws `IllegalStateException`. `install` in the controller catches `LicenseException` and
  `IOException` only, so the request ends in the generic 500: the license in force has been replaced, and neither
  `license.installed` nor a failed event is audited. `resetClock` in the same class already catches
  `IOException | RuntimeException`.
- **Code excerpt** (`LicenseController.install`):
  ```java
  } catch (IOException e) {
    String why = "The license could not be saved to " + licensing.manager().licenseLocation() + ": " + e.getMessage();
    audit.event("license.installed").target("license", Licensing.PRODUCT, "License").failed(why);
    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", why));
  }
  ```
  (`LicenseManager.remember`: `throw new IllegalStateException("Cannot keep the license revision in " + store.location() + …`)
- **Recommended fix:** `catch (IOException | RuntimeException e)` there, audit `license.installed` as failed with the
  message, and say in it that the file may already have been replaced; then call `refreshLicense()` so this replica's
  snapshot matches the store.
- **Effort / regression risk:** S / Low
- **Regression test:** `LicenseController` test with a `LicenseStore` whose `raiseRevision` throws `IOException` after
  `writeLicense` succeeded: expect a `license.installed` audit event with outcome failure and a JSON error body.
- **Evidence:** the code cited.
- **Lead verification:** Code analysis by the reviewer; the I/O error was not provoked.

#### P2-CLU-07: A result saved after its analysis was deleted comes back and is never removed

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. Fix incomplete (CLU-06).
- **Status:** fix incomplete for CLU-06. Batch F put `delete` under the document's lock so a concurrent `put` cannot
  interleave; a `put` that simply arrives later still recreates the document. (Mostly the analysis slice's code; reported
  here because CLU-06 is in this slice's list.)
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): as P2-JOB-07, and for what still slips through (a replica on an earlier release, a crash between the two steps): `AnalysisResultCleanup` removes, when the application is ready, stored results that are at least an hour old and whose analysis no longer exists (`AnalysisResultStore.removeOrphans`: files in file mode, `analysis-result/…` documents with the shared database, listed before the analyses are read). Tests: `AnalysisResultStoreTest` and `SharedAnalysisResultStoreTest` (one new case each).
- **Category / Severity / Confidence:** Resource leak (database or disk) / **Low** / **Confirmed** by code analysis
- **Location:** `web/AdminAnalysisController.java:159-170` (`delete`) and `:190-205` (`run`);
  `analysis/AnalysisResultStore.java:70-84` (`save`), `:113-121` (`delete`); `cluster/SharedDocuments.java:113-121` (`put`)
- **What happens:** an administrator starts a saved analysis (a background job that may run for minutes) and then deletes
  the analysis. `delete` removes the definition and the stored result. When the job finishes, it calls
  `results.save(id, …)`, which creates `analysis-result/<id>` again (`put` is an upsert; in file mode a new file), and the
  following `store.update` changes nothing because the definition is gone. Nothing lists or deletes result documents
  without a definition, so the result (up to several megabytes) stays in `dsp_document` or `DATA_DIR/analysis-results`
  for good. Each occurrence adds one.
- **Code excerpt** (`AdminAnalysisController.run`):
  ```java
  AnalysisResult r = analysis.run(user, a);
  results.save(id, new AnalysisResultStore.Stored(a.updatedAt(), user.username(), r));
  ```
- **Recommended fix:** save inside the configuration update, only if the analysis still exists (or check after saving and
  delete again); cancel the analysis's running job in `delete`; optionally sweep `analysis-result/%` documents and files
  whose id is not in the configuration at start.
- **Effort / regression risk:** S / Low
- **Regression test:** start a run with a gate in `AnalysisService`, delete the analysis, release the gate, assert
  `results.load(id)` is null and no `analysis-result/<id>` document or file exists.
- **Evidence:** the code cited; `grep -rn "analysis-result"` finds no other reader or cleaner.
- **Lead verification:** Code analysis by the reviewer; not run.

#### P2-CLU-08: Migrations run on a connection with no read timeout and no lock timeout

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. Recorded as deliberate; consequences were not.
- **Status:** recorded as deliberate in a code comment ("Migrations connect on their own, without the pool's timeouts: a
  migration may rightly take longer than a request's statement"); the consequences below are not recorded
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): the connection migrations run on waits at most 30 s for a lock and 15 minutes for an answer; a migration that cannot get its lock fails the start, the instance is restarted by its supervisor and tries again (`SharedDatabase`). Test: `DatabaseTimeoutsTest.aMigrationThatCantGetItsLockFailsTheStartInsteadOfWaiting` (PostgreSQL; uses a hook this batch adds, so it was not run against the code before it). A migration statement that needs longer than 15 minutes on a very large installation would now fail the start; the 11 shipped migrations were not timed on production-size data.
- **Category / Severity / Confidence:** Reliability at start and during rolling upgrades / **Low** / **Confirmed** for
  the settings by probe 2, the scenarios by reasoning
- **Location:** `cluster/SharedDatabase.java:84-88`
- **What happens:** probe 2 shows what such a connection has: `statement_timeout=0 lock_timeout=0 idle_in_tx=0
  keepalives_idle=7200 … driverNetworkTimeoutMs=0`, against `30s / 0 / 1min / 30 / 45000` for the application's.
  (a) If the database stops answering while Flyway reads its history table or runs a statement (a failover at the wrong
  moment, a silently dropped connection), the start blocks with no log line until something outside restarts the pod.
  (b) A migration that needs a strong lock (V14's `ALTER TABLE dsp_sso_request`, V16's two `CREATE INDEX` on `dsp_job`)
  waits without limit behind any open transaction on that table, and while it waits every other statement on the table
  queues behind it. With replicas from Batch J on, their own 30 s / 60 s limits bound this; a replica older than that,
  or any other client with an open transaction, does not.
  For the migrations as they are today the tables are small and the statements quick (V14's column has a constant
  default, V16's table holds about a day of jobs), so this is about the next migration on a large table as much as these.
- **Code excerpt:**
  ```java
  var result = Flyway.configure().dataSource(connections.url(), connections.username().isBlank() ? null : connections.username(),
      password == null || password.isEmpty() ? null : password).locations("classpath:db/migration").load().migrate();
  ```
- **Recommended fix:** give Flyway a `DataSource` built with a generous `socketTimeout` (for example 15 minutes) and
  `tcpKeepAlive`, and `initSql("SET lock_timeout = '30s'")`, so a blocked DDL fails the start with a clear message
  instead of stalling the table; build indexes on tables that can be large in a non-transactional migration with
  `CREATE INDEX CONCURRENTLY` (P2-CLU-01's index is the first such case).
- **Effort / regression risk:** S / Low
- **Regression test:** hold `LOCK TABLE dsp_job IN ACCESS EXCLUSIVE MODE` in one session, start the application against a
  schema at V15, assert the start fails within the lock timeout and names the lock.
- **Evidence:** probe 2 output; the code cited.
- **Lead verification:** Settings shown by the reviewer's probe; scenarios by reasoning.

#### P2-ENT-07: Import: an LDIF record with several values for a single-valued field keeps the first and drops the rest without a word; an import that stops early leaves no `data.imported` event

- **Classification (lead):** severity **Low**, confidence **Confirmed (reviewer's probe)**, effort S. First-pass gap.
- **Status:** first-pass gap (code older than 5792c26; ENT-21 changed neighbouring lines).
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): an LDIF record with two values for a single-valued field is refused with a message that names the field (the first value was taken silently); an import that is cancelled, times out or fails is audited as `data.imported` with `stopped` and how many rows were tried; after 5 rows in a row the directory did not answer for, the import stops and reports the remaining rows as not tried (`EntryTransfer`). Tests: `TransferTest.anLdifRecordWithTwoValuesForASingleValuedFieldIsRefused`, `.anImportThatIsCancelledIsStillOnRecord`, `.anImportGivesUpOnADirectoryThatDoesNotAnswer` (each fails before the batch).
- **Category / Severity / Confidence:** Functional, audit / Low / Confirmed by probe for the dropped value (`p11`); the missing event by code analysis.
- **Location:** `backend/src/main/java/com/winllc/dsp/transfer/EntryTransfer.java:324` (`parseLdif`), `341-373` (`run`).
- **What happens:** (a) `mail: a` and `mail: b` in one record, `mail` being single-valued in the form, import `a`; `b` is neither an error nor listed among the ignored attributes, although `FormValidator` would say "accepts a single value" if it were given both. A dry run shows nothing either. (b) `run` writes the `data.imported` event only after the last row. When the job is cancelled (`checkCancelled` throws), the audit store becomes unavailable or a row throws something `runRow` does not catch, the rows already written stay written (each audited on its own) and the import as a whole is not recorded. (c) With the directory unreachable every remaining row is still tried, on one of the two analysis threads, up to `IMPORT_MAX_ROWS` (5,000) times; how long each row then waits (connect and response time-outs) was not measured.
- **Root cause:** `vals.get(0)`; one summary event at the end with no `finally`; no stop after repeated "unavailable".
- **Impact and growth:** Data silently differs from the file; an auditor looking for imports misses a partial one.
- **Code excerpt:**
  ```java
          values.put(f.attribute(), f.multiValued() ? vals : vals.isEmpty() ? "" : vals.get(0));
  ```
- **Recommended fix:** Pass the whole list for a single-valued field and let validation refuse the row. Write `data.imported` in a `finally`, with `cancelled` / `aborted` and the counts so far. Stop after a few consecutive rows that failed with `UNAVAILABLE` and mark the rest as not tried.
- **Effort / Regression risk:** S / Low.
- **Regression test or measurement:** `TransferTest`: an LDIF record with two `mail` values is a row error; a cancelled import of 100 rows leaves one `data.imported` event with the rows written so far.
- **Evidence:** `p11/.../LdifProbe.java`: `LDIF row 1: values={uid=ann, cn=Ann Lee, sn=Lee, mail=ann@example.com, telephoneNumber=[1, 2]} ignored=[] error=null` for a record with `mail: ann@example.com` and `mail: ann.lee@example.org`.
- **Lead verification:** Not re-run by the lead.

#### P2-ENT-10: A sponsor's renewal is "add the new date, delete the old one" with the permissive control: two renewals at once leave two end dates

- **Classification (lead):** severity **Low**, confidence **Confirmed (reviewer's probe)**, effort S. First-pass gap.
- **Status:** first-pass gap (code older than 5792c26: `renew` already called `changeValues` there, and the permissive control dates from `79dc4c4`).
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): a sponsor's renewal makes the new date the field's value on condition that the attribute still holds what was read, instead of adding the new date and deleting the old one under the permissive control: of two renewals at once the second is answered 409 and the entry has one end date (`EntryExpiryService`, `EntryService.replaceValues`). Test: `EntryExpiryTest.ofTwoRenewalsAtOnceTheSecondIsRefused` (before the batch both dates were left).
- **Category / Severity / Confidence:** Functional, concurrency / Low / Confirmed by probe for the two values (`p8`); the order problem on Active Directory is Potential (not verified).
- **Location:** `backend/src/main/java/com/winllc/dsp/expiry/EntryExpiryService.java:263` (`renew`); `service/EntryService.java:1318-1319` (`changeValues`).
- **What happens:** `renew` reads the current date and asks `changeValues` to add the new value and remove the old. The permissive-modify control makes a DELETE of a value that is no longer there a no-op, so when two sponsors (or two clicks) renew from the same old value, the second change adds its date without removing the first one's. With an attribute the schema allows several values of, the entry then has two end dates and `e.first(...)` decides which one counts, for the daily run and for the next renewal. With a single-valued attribute the second request fails with the directory's schema error (400) where a 409 "already ends on ..." would be the fitting answer. Also, the ADD is sent before the DELETE: a directory that checks single-valuedness after each modification rather than at the end would refuse every renewal (Active Directory may; not verified).
- **Root cause:** A value swap built from value-level changes meant for member lists.
- **Impact and growth:** Rare (the window is `renew`'s two reads and one write), and only where the end-date attribute may hold several values in the directory's schema; the result is a second end date that stays.
- **Code excerpt:**
  ```java
      if (!toAdd.isEmpty()) changes.add(LdapDirectory.modification(ModificationType.ADD, attr, toAdd));
      if (!toRemove.isEmpty()) changes.add(LdapDirectory.modification(ModificationType.DELETE, attr, toRemove));
  ```
- **Recommended fix:** For the renewal, REPLACE the attribute on condition that it still has the old value (`asRead`, as `doUpdate` does), answering 409 otherwise; in `changeValues`, send the DELETE before the ADD.
- **Effort / Regression risk:** S / Low.
- **Regression test or measurement:** With an interceptor that applies another renewal between `renew`'s read of the entry and its write: the second answers 409 and the entry has one end date. Without a fix, on an attribute the schema allows several values of, it answers 200 and leaves two.
- **Evidence:** `p8/SwapProbe.java`: `description: ADD 20270115 + DELETE 20261231 -> ok`, `description: ADD 20270131 + DELETE 20261231 -> ok`, `description now = [20270115, 20270131]`; `displayName` (single-valued): the second is `SCHEMA_VIOLATION`.
- **Lead verification:** Not re-run by the lead.

#### P2-ENT-11: Only `member`, `uniqueMember` and `memberUid` are protected against a partial (ranged) read: another attribute returned in ranges looks empty and a save replaces it

- **Classification (lead):** severity **Low**, confidence **Potential**, effort S. First-pass gap.
- **Status:** first-pass gap (code older than 5792c26: the guard dates from `b42ea29`).
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): any attribute the directory returned in ranges (`;range=`) is marked on the entry as read in part, and a save that would replace it is refused with 409 `ranged_values`, as member lists already were (`DirectoryEntry`, `EntryService`); sent back empty, as the form showed it, it is not a change. Test: `TransferTest.anyAttributeReadInRangesIsNeverReplacedByTheForm` (before the batch the attribute was replaced by the part read). **Not verified on Active Directory**, the only directory that answers this way; the embedded test directory is made to.
- **Category / Severity / Confidence:** Functional, data loss / Low / Potential (code analysis; needs Active Directory to verify).
- **Location:** `backend/src/main/java/com/winllc/dsp/service/EntryService.java:1065` (`doUpdate`); `ldap/LdapDirectory.java:1070` (`toEntry`).
- **What happens:** Active Directory returns an attribute with more values than its range limit under the name `attr;range=0-1499`. `toEntry` keeps that name, so `current.values("attr")` is empty. For the three member attributes a save is refused (`ranged_values`). For any other multi-valued form field (a linked attribute other than `member`, or a group type whose member attribute is not one of the three), the editor shows no values, and adding one sends a REPLACE with that single value. As far as I know Active Directory does not list the assertion control (1.3.6.1.1.12) among its supported controls, in which case the "still as read" condition is not applied there either (not verified).
- **Root cause:** The guard tests `MEMBER_ATTRIBUTES.contains(key)` instead of "this attribute came back in ranges".
- **Code excerpt:**
  ```java
      if (MEMBER_ATTRIBUTES.contains(key)) {
  ```
- **Recommended fix:** Refuse a whole-list change of any attribute for which the entry holds a `;range=` key, before the member branch.
- **Effort / Regression risk:** S / Low.
- **Regression test or measurement:** With an in-memory interceptor that returns `description` as `description;range=0-1`, a save of `description` answers 409 `ranged_values`.
- **Evidence:** Code reading only.
- **Lead verification:** Not run; needs Active Directory.

#### P2-FEC-08: Labels of a multi-valued directory drop-down are requested in one URL: above 200 values the server refuses, and every add or remove asks for all of them again

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap. `useFieldLabels` (list pages) was given chunks of 50; `useOptionLabels` (entry details and the edit form) was not.
- **Remediation:** **Fixed in part in Batch P2-I** (`aa145b8`): `useOptionLabels` asks in requests of at most 50 values and remembers what it has asked for: a value that is added asks for its own label only, a removed one for nothing, and a field with more than 200 values shows labels again. Not done: labelling only the values that are rendered; every value's label is still asked for, 50 at a time. The hook now returns `{ data }` only; its two callers (`EntryForm`, `EntryDetails`) use nothing else. Test: `components/__tests__/option-labels.test.tsx`.
- **Category / Severity / Confidence:** Functional and performance bug / Low / Confirmed by code analysis of client and server; not executed.
- **Location:** `web/src/api/hooks.ts:240-253` (`optionLabelsQuery`, `useOptionLabels`); callers `web/src/components/EntryDetails.tsx:23` and `web/src/components/EntryForm.tsx:58`. Server: `DirectoryController.options`: `values.size() > 200 ... throw ApiException.badRequest("Too many values")`.
- **What happens:** For a group whose `member` field is a directory-search drop-down (the demo configuration's `f-member`), the entry page asks for the labels of all members in one GET with one `value=` parameter per member. With more than 200 members the server answers 400, the query is not retried (4xx), and all members are shown by their RDN value or raw stored value instead of the configured label. Below 200, the request line can still exceed the 32 KB limit of nginx and the API when the values are long (more than about 160 bytes each once URL-encoded, at 200 values). In the edit form the query key contains the sorted value list, so adding or removing one member sends a new request for every label.
- **Root cause:** No chunking and no cap in `useOptionLabels`.
- **Impact:** Wrong display for large groups; one failed request per page view. Grows with group size.
- **Code excerpt:**
  ```ts
  export const useOptionLabels = (definitionId: string, fieldId: string, values: string[], enabled: boolean) => {
    const source = useContext(OptionsSourceContext);
    return useQuery({ ...optionLabelsQuery(source, definitionId, fieldId, values), enabled: enabled && values.length > 0 });
  };
  ```
- **Recommended fix:** Build `useOptionLabels` on the same chunking as `useFieldLabels` (`LABELS_PER_REQUEST = 50`, `useQueries`), so that a changed value list reuses the chunks already cached. For very large lists label only what is rendered (see P2-FEC-02, point 3).
- **Effort / Regression risk:** S / Low.
- **Regression test:** vitest: render `FieldValue` with 201 values; expect five requests of at most 50 values and the labels shown.
- **Evidence:** code above; no mention of `useOptionLabels` or "Too many values" in `docs/audit`.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEC-11: `LineChart` throws while rendering if its data gets shorter while a point is highlighted

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap
- **Remediation:** **Fixed in Batch P2-I** (`38dec85`): the highlighted point is shown only while the data still has it, and nothing is highlighted in a chart without rows. Test: `components/__tests__/line-chart.test.tsx` (both of its tests fail with the fix switched off).
- **Category / Severity / Confidence:** Functional bug, page error / Low / Confirmed by code analysis of the render path; the gesture was not reproduced in a browser.
- **Location:** `web/src/components/charts/LineChart.tsx:17` (`hover` state), `:97-99`.
- **What happens:** `hover` keeps the index under the pointer until the pointer leaves the chart. `useBackgroundQuery` keeps the previous result as placeholder, so the same `LineChart` instance receives new rows. If the pointer rests on the preview at index 20 and the user shortens the series from the keyboard (for example "Show the last" from 24 to 6 in the explorer, focus in the editor, pointer over the chart), the next render evaluates `rows[hover].value` with `rows[20]` undefined. The error boundary replaces the page; in the explorer the unsaved chart settings survive only in the URL.
- **Root cause:** A stored index is used without checking it against the current data. `DonutChart` has the same kind of state but guards it (`focused ? ... :`).
- **Code excerpt:**
  ```tsx
  {hover !== null && hover !== last && (
    <circle cx={x(hover)} cy={y(rows[hover].value)} r={4} className="viz-dot" style={{ fill: 'var(--series-1)' }} />
  )}
  ```
- **Recommended fix:** `const shown = hover !== null && hover < rows.length ? hover : null;` and use `shown` in the render; also guard `showAt` for empty rows.
- **Effort / Regression risk:** S / Low.
- **Regression test:** vitest: render with 24 rows, fire `pointerMove` near the right edge, re-render with 6 rows, expect no throw.
- **Evidence:** code above. `MetricView` guards empty rows before rendering any chart, so the empty case is not reachable today.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEC-12: A failed person search in the group pages shows nothing

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. Fix incomplete (FE-15).
- **Status:** fix incomplete for FE-15 (error and empty states; the group page's read was fixed, the search inside it was not)
- **Remediation:** **Fixed in Batch P2-I** (`d0370c8`): a failed search for people is shown under the search box. Test in `components/__tests__/error-states.test.tsx`.
- **Category / Severity / Confidence:** Functional bug, missing error state / Low / Confirmed by code analysis.
- **Location:** `web/src/components/groups/GroupParts.tsx:347-357` (`PersonSearch`).
- **What happens:** When the people search fails (directory unreachable, 403, 429), `people.data` is undefined, "Searching…" disappears and the result list is empty, with neither "No one matches" nor an error. An owner trying to add a member sees a search that finds nobody.
- **Code excerpt:**
  ```tsx
  {people.isFetching && <li className="muted small">Searching…</li>}
  {!people.isFetching && people.data?.length === 0 && <li className="muted small">No one matches “{who}”.</li>}
  ```
- **Recommended fix:** `{people.isError && !people.isFetching && <li><ErrorAlert error={people.error} /></li>}`.
- **Effort / Regression risk:** S / Low.
- **Regression test:** `error-states.test.tsx`: mock the people endpoint with 500, expect the message.
- **Evidence:** code above.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEC-13: Every 401 of a burst runs the full "session gone" handling, including its own `/api/auth/me`

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. New.
- **Status:** new
- **Remediation:** **Fixed in Batch P2-I** (`a528f18`): while the check that follows a session's end is on its way, further 401 answers start no other one. Test in `components/__tests__/session.test.tsx` (fails with the fix switched off). In a browser: after a page whose requests were all answered 401, the sign-in page showed the notice once.
- **Category / Severity / Confidence:** Reliability, duplicated requests / Low / Potential: code analysis; the multiplication is certain, the consequences with certificate auto-login were not executed.
- **Location:** `web/src/api/client.ts:68`, `:86`; `web/src/lib/auth.tsx:71-79`.
- **What happens:** When a session has expired and the user returns to a page with several queries, each of the N responses with 401 calls the handler: N times `qc.clear()` and N parallel `/api/auth/me`. With certificate auto-login enabled, each of those `/me` calls is a certificate sign-in on the server (`AuthController.me`: `signIn.admit(request, "x509")`, `x509.authenticate`, `establishSession`): N sign-ins counted against the per-address limit of 30 a minute (shared by everyone behind one NAT), N sessions established and N sign-in audit events for one expiry. The responses race, so a late one carrying a limiter refusal can leave the login page showing an error although an earlier one signed the browser in.
- **Root cause:** The handler is not idempotent per expiry.
- **Recommended fix:** Keep one in-flight `checkSession` promise and reuse it; skip the handler when the user is already null and a check is in flight.
  ```ts
  const inFlight = useRef<Promise<void> | null>(null);
  const checkOnce = () => (inFlight.current ??= checkSession().finally(() => { inFlight.current = null; }));
  ```
- **Effort / Regression risk:** S / Low.
- **Regression test:** vitest: three requests answered 401 at once produce one `/api/auth/me` call.
- **Evidence:** code read as listed. The first pass's "no loop" statement holds: `/api/auth/me` itself answers 200.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEP-07: DirectoryPage search/URL sync (FE-10 fix) re-applies a stale search when the URL changes again within the 300 ms debounce

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. Fix incomplete (FE-10).
- **Status:** fix incomplete for FE-10 (Batch N). The AuditPage half of the same fix holds (its effects depend on `[debounced]` and `[urlText]` only).
- **Remediation:** **Fixed in Batch P2-I** (`6997e5c`): the effect that writes the typed search into the address runs only when the debounced text changes; it reads the router's latest setter from a ref. Tests in `components/__tests__/url-search.test.tsx` (two fail with the fix switched off).
- **Category / Severity / Confidence:** Functional bug, URL and history / **Low** / **Confirmed by probe**.
- **Location:** `web/src/pages/DirectoryPage.tsx:73-98` (the two effects around `pushed`).
- **What happens:** the first effect depends on `setParams`, whose identity changes every time the URL's search changes (react-router 7.18.5: `useCallback(…, [navigate, searchParams])`). After a navigation that changes `q`, the box is updated at once but `debounced` still holds the old text for 300 ms. If the URL changes again inside that window, the first effect runs again with `pushed.current` (new) different from `debounced` (old) and writes the old search back.
  - S1: on `/d/staff?q=ann`, click the directory's sidebar link (`/d/staff`), then "Next" within 300 ms: URL trail `/d/staff -> /d/staff?page=2 -> /d/staff?q=ann -> /d/staff`; the Next click is lost and four entry requests are sent, one for the abandoned `q=ann`.
  - S2: history `[/d/staff?q=ann, /d/staff]`; press Back then Forward quickly: after 1 s the URL is `/d/staff?q=ann` with "ann" in the box; Forward was undone and the forward entry rewritten. With 500 ms between the two presses the result is correct.
- **Root cause:** an effect meant to react to typing also re-runs on every URL change, with a debounced value that lags the box.
- **Impact:** an occasional lost click or a Back/Forward that does not stick, plus a wasted search request. No data effect.
- **Code excerpt:**
  ```tsx
  useEffect(() => {
    if (pushed.current === debounced) return;
    pushed.current = debounced;
    setParams((prev) => { ... }, { replace: true });
  }, [debounced, setParams]);
  ```
- **Recommended fix:** make the effect depend on `[debounced]` only (keep `setParams` in a ref updated every render), and in the URL-driven effect also reset the debounced value (or keep a `fromUrl` ref and skip one debounce tick), as AuditPage does.
- **Effort / Regression risk:** S / Low.
- **Regression test:** vitest with fake timers: MemoryRouter at `?q=ann`, navigate to no query, navigate to `?page=2` 50 ms later, advance 400 ms, expect `?page=2`.
- **Evidence:** ran `probe-directory.tsx` (both scenarios and the 500 ms control); read the react-router source for `setSearchParams`.
- **Lead verification:** Reviewer's probe; not re-run.

#### P2-FEP-08: Metrics overview says "Directory not found" while the summary is being computed in the background, and when it failed

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap.
- **Remediation:** **Fixed in Batch P2-I** (`67a4528`): while the list of directories is still counted in the background the page shows the count's progress, and an error when the list could not be read; "Directory not found" is said only once the list is there and does not have the directory. Test: `components/__tests__/metrics-overview.test.tsx`.
- **Category / Severity / Confidence:** Functional bug, loading state / **Low** / **Confirmed by probe**.
- **Location:** `web/src/pages/metrics/OverviewPage.tsx:34-37`; `web/src/api/hooks.ts` `useBackgroundQuery` (returns `data: undefined`, `isLoading: false` once the 202 has arrived).
- **What happens:** `/api/metrics/summary` answers 202 with a job when the count takes longer than the 2 s wait (large directory, cold 60 s cache). On a deep link or a reload of `/metrics/<slug>` the page then shows "Directory not found — It doesn't exist, or you don't have access to it." until the job ends; the same text appears when the summary request failed with 500/503 (the error is not shown).
- **Code excerpt:**
  ```tsx
  if (summary.isLoading) return <Spinner label="Loading…" />;
  if (!def) {
    return (<EmptyState title="Directory not found" …>It doesn't exist, or you don't have access to it.</EmptyState>);
  ```
- **Probe output:** page text while the job runs: `"Directory not foundIt doesn't exist, or you don't have access to it.Back to metrics"`.
- **Recommended fix:** `if (summary.isLoading || summary.job) return <JobProgress … /> or the spinner; if (summary.error && !is404) return <ErrorAlert …/>`; "not found" only for 404/403.
- **Effort / Regression risk:** S / Low. **Regression test:** the probe as a vitest (202 answer → no "not found" text).
- **Evidence:** read `OverviewPage.tsx`, `useBackgroundQuery`, `MetricsController.summary`; ran `probe-overview.tsx`.
- **Lead verification:** Reviewer's probe; not re-run.

#### P2-FEP-09: Request failures and out-of-range pages are shown as "nothing here" on pages the FE-15 fix did not cover

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. Fix incomplete (FE-15).
- **Status:** fix incomplete for FE-15 (it was applied to GroupPage's 404-versus-error and DirectoryPage's "Nothing on this page"; these remain).
- **Remediation:** **Fixed in Batch P2-I** (`6b5e2e3`): each of the named pages shows the error of a failed request, keeps its empty state for a list that was read and is empty, and says "not found" only for a 404 (or when the list was read and does not have the item): the groups page (directories, groups to join, own requests, requests to review, decided requests), the definition, analysis and dashboard editors, the analysis results, the dashboard page, and a webhook's deliveries. A group's member list that got shorter under the page shown goes to the page that is now the last. Test: `components/__tests__/failed-requests.test.tsx`.
- **Category / Severity / Confidence:** Error handling / **Low** / **Confirmed by code analysis**.
- **Locations and what the user sees when the request fails (500, 503, network) or the session/licence refuses it:**
  - `pages/GroupsPage.tsx:34` — `if (!dirs.data?.length)` → "No groups to join. Your administrator hasn't opened any group directory to requests." (`dirs.error` never rendered).
  - `pages/GroupsPage.tsx:262` (`MyRequests`) — `if (!list.length)` returns "No requests" before the `ErrorAlert` further down is reached.
  - `pages/GroupsPage.tsx` (`Review`) — `decided.error` never rendered; the "decided" list is simply empty.
  - `pages/admin/DefinitionEditorPage.tsx:55` — `new Error('Definition not found')` whatever `defs.error` is.
  - `pages/admin/AnalysisEditorPage.tsx:177` — "Analysis not found" for any error; endless "Loading…" for a new analysis when definitions fail (see P2-FEP-02).
  - `pages/metrics/DashboardEditorPage.tsx:83` and `DashboardPage.tsx:34` — "Dashboard not found" for any error.
  - `pages/admin/AnalysisResultsPage.tsx:22` — "Result not available" for any error.
  - `pages/admin/IntegrationsPage.tsx:344` (`Deliveries`) — "No deliveries yet. Send a test event…" when the deliveries request failed.
  - `pages/admin/PermissionsPage.tsx` (`AddGrant`) — `subjects.error` never rendered: a directory that is down looks like "no such person".
  - `pages/GroupPage.tsx:463` (Members) — after removing the last member of the last page the server returns an empty page (`GroupService.members`: past the end is an empty page) and the card shows "This group has no members." above "Page 3 of 2".
- **Impact:** wrong diagnosis by the user ("I have no requests", "the dashboard was deleted"), most visibly during a directory or database outage; no data effect.
- **Recommended fix:** in each place render `<ErrorAlert error={…} />` before the empty state and show the empty state only when `data` is defined and empty; in Members clamp `page` to `pages` when `data.total` shrinks (`useEffect(() => { if (page > pages) setPage(pages) }, [page, pages])`).
- **Effort / Regression risk:** S / Low. **Regression test:** one vitest per page with the request rejected, asserting the empty-state text is absent.
- **Evidence:** read each page; `GroupService.members`.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEP-11: Explorer ignores a navigation to another chart (`?w=`) while it is open and rewrites the URL back

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort S. First-pass gap.
- **Status:** first-pass gap (`ExplorerPage.tsx` last changed 2026-10-10).
- **Remediation:** **Fixed in Batch P2-I** (`05a6996`): the explorer remembers the chart it last showed or wrote into the address; another chart there (a "View" link, Back or Forward) is shown, with a fresh settings form. An address without a chart still gets the page's chart. Test: `components/__tests__/explorer-url.test.tsx` (fails with the fix switched off).
- **Category / Severity / Confidence:** Functional bug, URL and history / **Low** / **High confidence** (code analysis; not run).
- **Location:** `web/src/pages/metrics/ExplorerPage.tsx:84, 100`.
- **What happens:** the widget is read from the URL only when the component mounts; an effect then writes the current widget to the URL whenever they differ. A notification "View" link of a finished chart X (its `returnTo` is the explorer with X's `?w=`), clicked while the explorer shows chart Y, changes the URL to X; the page keeps Y and the effect replaces the URL with Y's. The user cannot open the result they were told is ready without leaving the page first. Back/Forward between two explorer URLs behaves the same way.
- **Code excerpt:**
  ```tsx
  const [widget, setWidget] = useState<MetricWidget | null>(() => decodeWidget(params.get('w')));
  ...
  if (params.get('w') !== next) setParams({ w: next }, { replace: true });
  ```
- **Recommended fix:** follow the URL when it changes from outside: keep the last value this page wrote in a ref; when `params.get('w')` differs from it, `setWidget(decodeWidget(…))` instead of rewriting (the `pushed` pattern of DirectoryPage, with the correction of P2-FEP-07).
- **Effort / Regression risk:** S / Low.
- **Lead repro:** on a large demo directory open Explore, build chart X (its evaluation becomes a job), change to chart Y before it ends, wait for the "ready" toast, click View: the page still shows Y and the address bar returns to Y.
- **Evidence:** read `ExplorerPage.tsx`, `widgets.ts`, `JobsMenu.tsx`, `MetricsController.evaluate` (`returnTo`).
- **Lead verification:** Code analysis by the reviewer; not run in a browser.

#### P2-FEP-12: In the directory list, clicking an e-mail, phone or web link in a cell also opens the entry

- **Classification (lead):** severity **Low**, confidence **High confidence**, effort S. First-pass gap.
- **Status:** first-pass gap.
- **Remediation:** **Fixed in Batch P2-I** (`3b884fc`): a row of the directory list ignores a click that starts on a link or a control in one of its cells. Test: `components/__tests__/directory-list.test.tsx`. In a browser: a click on the e-mail link of a row left the list where it was, and a click elsewhere in the row still opened the entry.
- **Category / Severity / Confidence:** Functional bug / **Low** / **High confidence** (code analysis; needs a browser to see).
- **Location:** `web/src/pages/DirectoryPage.tsx:232` (`<tr key={e.dn} onClick={() => navigate(entryLink(e.dn))} className="row-link">`) with `components/EntryDetails.tsx:29-33` (`FieldValue` renders `<a href="mailto:…">`, `<a href="tel:…">`, `<a href=… target="_blank">` in list cells).
- **What happens:** the anchor's click bubbles to the row, so the mail client (or a new tab) opens *and* the list is replaced by the entry page. The first cell's own `<Link … onClick={(ev) => ev.stopPropagation()}>` shows the author knew about the bubbling; the links rendered by `Cell`/`FieldValue` in the other columns do not stop it.
- **Recommended fix:** in the row handler ignore clicks that started on an interactive element: `onClick={(ev) => { if ((ev.target as HTMLElement).closest('a,button,input')) return; navigate(…) }}`.
- **Effort / Regression risk:** S / Low. **Lead repro:** a definition whose list shows an e-mail-format field; click the address in the list.
- **Evidence:** read `DirectoryPage.tsx`, `EntryDetails.tsx` (URL links are limited to `^https?://`, so no script URL issue).
- **Lead verification:** Code analysis by the reviewer; not run in a browser.

#### P2-FEP-13: A failed license status request is shown as "not licensed"; the "License installed" confirmation is lost on first install; an unreadable file is an unhandled rejection

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap (third item: FE-17 class).
- **Status:** first-pass gap; third item is the FE-17 class.
- **Remediation:** **Fixed in Batch P2-I** (`6b66707`): a license status that could not be read is not asked for again by every part of the page that appears (`retryOnMount: false`), and asking again no longer replaces the application by a spinner; pages that depend on a licensed feature, and the home page, say that the license could not be checked, with the reason and "Try again", instead of "not licensed". Installing the first license answers with a notification, and a license file that cannot be read is reported. Tests in `components/__tests__/license.test.tsx`. In a browser, with the status request failing: three requests until the notice, none in the 8 s after it, and "Try again" read the status. Left: the menu still hides the entries of licensed features while the status is unknown (it did before); their pages are reached by address and say why.
- **Category / Severity / Confidence:** Error handling / **Low** / **Confirmed by code analysis**.
- **Location:** `web/src/lib/license.tsx` (`useFeature`, `RequireLicense`, `RequireAnyLicense`), `web/src/pages/HomePage.tsx` ("Directories are not licensed"), `web/src/pages/admin/LicensePage.tsx` (`UploadForm.submit`, `readText`), `web/src/api/hooks.ts:131-137` (`useLicense`, refetch every 5 min).
- **What happens:**
  1. `GET /api/license` fails (503 during a restart, a network blip) when the app loads: `featureEnabled(undefined, …)` is false and `loading` is false, so the home page says "Directories are not licensed", every licensed route shows "… is not licensed. Ask your administrator about a license that does", and the menu loses its entries, until the 5-minute refetch. The comment says unknown "counts as not enabled"; the consequence is a false statement about the license rather than an error with a retry.
  2. Installing the first license: `useLicenseUpload.onSuccess` writes the new status into the cache, `LicenseGate` swaps the unlicensed shell for the full one, `LicensePage` is remounted and `upload.data` (the "License installed" alert with the result) is gone.
  3. `const submit = async () => { if (!file) return; upload.mutate(await readText(file)); };` has no catch: a file that cannot be read (removed, permission) is an unhandled rejection and nothing is shown.
- **Recommended fix:** return `{ enabled, loading, error }` from `useFeature` and render an error with "Try again" in `RequireLicense`/HomePage when the status is unknown; show the install result with a toast (survives the remount); wrap `readText` in try/catch and `toast.error`.
- **Effort / Regression risk:** S / Low. **Regression test:** vitest of `RequireLicense` with the license query rejected (expects no "is not licensed" text).
- **Evidence:** read `license.tsx`, `HomePage.tsx`, `LicensePage.tsx`, `App.tsx` (`LicenseGate` placement), `useLicenseUpload`.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEP-14: The audit-token secret dialog can be closed by Escape or a click outside; the secret is shown once

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap (inconsistent with IntegrationsPage, which was fixed before the audit).
- **Remediation:** **Fixed in Batch P2-I** (`2f0d674`): the dialog with a new audit API token closes only with Done, as the secrets of the integrations page do. On both pages the dialog belongs to the page and the answer is awaited, so the secret is also shown when its tab was left before a slow answer came. Not covered: leaving the page altogether before the answer; the token or webhook then exists and its secret was never shown (revoke it and create another). Tests in `components/__tests__/audit.test.tsx` and `integrations.test.tsx`.
- **Category / Severity / Confidence:** Usability with an operational cost / **Low** / **Confirmed by code analysis**.
- **Location:** `web/src/pages/admin/AuditPage.tsx:732-735` (`<Modal open={!!created} onClose={() => setCreated(null)} title="Token created" …>`); compare `IntegrationsPage` `SecretModal`, which passes `dismissible={false}` with the comment "Closed only with Done: an Escape or a stray click must not lose a secret shown once."
- **What happens:** a stray click on the backdrop or Escape closes the dialog before the token was copied; the token must be revoked and created again (and the SIEM reconfigured if it was half pasted). Related: here (`create.mutate({ … }, { onSuccess: (r) => { setCreated(r); … } })`) and in IntegrationsPage the secret reaches the page through a `mutate`-level callback, which TanStack Query does not call once the component has unmounted (leaving the page or switching tab during a slow create), so the token exists server-side and its secret is never shown.
- **Recommended fix:** `dismissible={false}` on the token dialog; read the secret from the mutation's `data` (or a hook-level `onSuccess` that stores it in state above the tab) instead of a call-site callback.
- **Effort / Regression risk:** S / Low. **Evidence:** read both pages and `components/ui.tsx` `Modal`.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEP-15: Definition editor: choosing "Read-only white pages" and then going back leaves "every signed-in user can read" on; a definition whose LDAP directory is no longer configured is silently pointed at the first directory

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap.
- **Remediation:** **Fixed in Batch P2-I** (`1c710e3`): going back from "Read-only white pages" to "Read / write directory" puts "Every signed-in user can read" back as it was, unless it was set by hand meanwhile. A definition whose LDAP directory is not configured is shown as "(not configured: <id>)", with a select also when there is one directory, a message, and no preview; it is saved only once a directory was chosen. Tests in `components/__tests__/directories.test.tsx` (three fail with the fix switched off). Seen and left: the editor's DN browser reads the default directory while the definition's own is not configured.
- **Category / Severity / Confidence:** Functional bug, form state / **Low** / **Confirmed by code analysis**.
- **Location:** `web/src/pages/admin/DefinitionEditorPage.tsx:369, 379` (mode cards) and the `ldapDirectory` fallback (`directoryList.find((x) => x.id === d.directory) ?? directoryList[0]`, saved as `directory: chooseDirectory ? ldapDirectory?.id : d.directory`).
- **What happens:** (a) the read-only card sets `{ mode: 'readonly', everyoneCanRead: true }`; the read/write card only sets `mode`. An administrator who clicks the read-only card to look at it and clicks back has silently opened a read/write definition to every signed-in user for reading; the checkbox shows it, but nothing draws attention to the change. (b) with two or more directories, a definition whose `directory` id is not in the list displays the first directory as if selected and saves it on the next Save, moving the definition (and, by default, its grants' subject directory) to another LDAP server; with one directory the select is hidden and Save fails with the server's "Unknown LDAP directory" and no control to fix it.
- **Recommended fix:** (a) remember the previous `everyoneCanRead` when switching to read-only and restore it when switching back; (b) when the saved directory is unknown, show an explicit "(not configured: <id>)" option selected and require a choice.
- **Effort / Regression risk:** S / Low. **Regression test:** vitest clicking the two cards in turn and asserting `everyoneCanRead` in the PUT body equals the loaded value.
- **Evidence:** read `DefinitionEditorPage.tsx`, `AdminDefinitionsController` save validation.
- **Lead verification:** Code analysis by the reviewer.

#### P2-GRP-07: The file import marks itself done when a replica has no file, so the file of the installation that ran alone is never imported

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. New (Batch O).
- **Status:** new (Batch O). `MembershipExpiries.importFile` does this correctly (`if (!Files.exists(path) || ...) return;`).
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): a replica that finds no request file records nothing, so the replica that holds the file still imports it; a file an earlier release set aside because of such an empty record is imported after all (`AccessRequests`). Tests: `SharedAccessRequestsTest.aReplicaWithoutTheFileDoesNotKeepTheReplicaWithItFromImporting` and `.aFileSetAsideBecauseOfAnEmptyImportIsImportedAfterAll` (PostgreSQL; both fail on the code before the batch).
- **Category / Severity / Confidence:** Data loss on migration / **Low** / Confirmed by probe 3 (`marker`).
- **Location:** `groups/AccessRequests.java:613-633` (`importFile`).
- **What happens:** when the shared database is turned on for an installation that kept its requests in `group-access-requests.json`, and a replica whose data directory lacks that file starts first, it writes the marker with `"requests":0`. The replica with the file then sees the marker, imports nothing, and renames its file to `.imported`. All open requests and the request history are gone from the portal, with no error.
- **Impact:** only where replicas have different data directories (hosts or volumes of their own). With the Helm chart's single shared claim every replica sees the file. The data is recoverable by hand from the `.imported` file.
- **Code excerpt:**
  ```java
  List<Request> stored = Files.exists(file)
      ? mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), new TypeReference<List<Request>>() {})
      : List.of();
  tx.executeWithoutResult(status -> {
    cluster.lockForTransaction("dsp_access_request:import");
    if (documents.get(IMPORTED).exists()) return;
    int n = insertAll(stored);
    documents.createIfAbsent(IMPORTED, "{\"from\":\"" + FILE + "\",\"requests\":" + n + "}");
  ```
- **Recommended fix:** return before the transaction when the file does not exist, as the end-date store does. The marker written by `importDocument()` still protects against a stale file where a document existed.
- **Effort / Regression risk:** S / Low.
- **Regression test:** the `marker` case of probe 3: start a store without the file, then one with it; the second must import the file's requests.
- **Evidence:** probe 3.
- **Lead verification:** Reviewer's probe; not re-run by the lead.

#### P2-GRP-08: A passing failure while removing an expired member postpones the removal by 24 hours

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. Consequence of the GRP-23 fix.
- **Status:** unstated consequence of the GRP-23 fix (the day's wait is documented for a refusal, such as a group that would be left empty).
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): a removal the directory did not answer for (unavailable, timed out, connection lost) is tried again at the next hourly run, and that run leaves the group for now instead of trying its other members against a directory that is not answering; a removal the directory refuses still waits a day (`GroupService.expire`). Tests: `MembershipEndDatesTest.aRemovalTheDirectoryDidNotAnswerIsTriedAgainAtTheNextRun` (fails before the batch: the next run does nothing) and `.aRemovalTheDirectoryRefusesIsNotTriedEveryHour`.
- **Category / Severity / Confidence:** Functional, access removal delayed / **Low** / Confirmed by code analysis.
- **Location:** `groups/GroupService.java:1840-1859` (`expire`), `:1712`.
- **What happens:** any `RuntimeException` from `memberships.change` (the directory dropped the connection after the group was read, a timeout, the audit store unavailable) records `lastAttempt`, and the record is skipped until `EXPIRY_RETRY` (24 h) has passed, although the job runs hourly. If the directory goes down during a run, every due member of the current group waits for a timeout in turn and gets the same penalty.
- **Code excerpt:**
  ```java
  } catch (RuntimeException e) {
    expiries.attempted(x, now);
  ```
- **Recommended fix:** record the attempt only for a refusal (an `ApiException`, or a `DirectoryException` whose code is a constraint or permission error). For connection errors and timeouts leave `lastAttempt` alone and stop the group's loop, so the next hourly run retries.
- **Effort / Regression risk:** S / Low.
- **Regression test:** make the directory fail one modify with a connection error; the next run (an hour later in test time) must remove the member.
- **Evidence:** code read.
- **Lead verification:** Code analysis by the reviewer; not re-run.

#### P2-GRP-09: A governed request whose submission times out is discarded, and the retry carries a new `Idempotency-Key`

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort M. Fix incomplete (GRP-04).
- **Status:** fix incomplete for GRP-04.
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): a governed request the console gave no answer for is kept, marked as not confirmed, and sent again under the same `Idempotency-Key`: when the user asks again, and from the 15-minute job. It is cancelled only after 10 minutes without a confirmation. The user is told the console did not answer (502) and that the request is kept. Tests: `GovernedRequestsTest.aSubmissionWithoutAnAnswerIsSentAgainAsTheSameRequest`, `.theJobSendsAnUnansweredSubmissionAgain`. They use a hook of the stand-in console that this batch adds, so they could not be run against the code before it. **Not verified against the real governance console**: that it honours `Idempotency-Key` as the stand-in does.
- **Category / Severity / Confidence:** Functional, duplicate or orphan requests in the console / **Low** / Confirmed by code analysis for the portal's side; what the console does with a repeated key is unknown.
- **Location:** `groups/GroupService.java:1350-1360`.
- **What happens:** the key is the reserved record's id. On any exception from `submit`, including a timeout or a connection lost after the console accepted the request, the record is deleted. The user sees an error and retries; that is a new record, a new id and a new key, so the console gets a second request and the first is unknown to the portal. A slow console is exactly when users retry. Separately, if the portal stops between `submit` and `attach`, the record stays `submitting` and is cancelled after 10 minutes although the console has it (documented).
- **Code excerpt:**
  ```java
  } catch (RuntimeException e) {
    requests.discard(reserved.id());
    throw e;
  }
  ```
- **Recommended fix:** discard only on a definite refusal (a 4xx mapped by `answer`). On a timeout or I/O error keep the record as `submitting` and let the refresh job send it again with the same key (or look it up by key), then cancel it only if the console answers that it has no such request.
- **Effort / Regression risk:** M / Medium (depends on the console honouring the key; confirm with its owners).
- **Regression test:** a stub that accepts the POST and then drops the connection; the user's second attempt must not produce a second POST with a different key.
- **Evidence:** code read.
- **Lead verification:** Portal side by code analysis; the console's handling of a repeated key is unknown.

#### P2-GRP-13: Governed requests in a console state the portal does not know stay open for ever; the "not found" safeguard passes when lookups work but requests answer 404

- **Classification (lead):** severity **Low**, confidence **Potential**, effort S. Fix incomplete (GRP-05).
- **Status:** fix incomplete for GRP-05.
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): a console "not found" cancels a request only when the run before got the same answer for it; an open governed request is closed in the portal (as closed by the portal, audited) after `GOVERNANCE_REQUEST_OPEN_DAYS` (new, default 180; 0 = never), so a request the console ended in a state the portal does not know no longer stays open and counts against the user's limit for ever. Tests: `GovernedRequestsTest.oneNotFoundDoesNotCancelARequest`, `.aRequestOpenLongerThanTheConsoleCanTakeIsClosed` (new hooks; not runnable on the code before the batch). The unknown states themselves are still not mapped: the console's list of states is not known here.
- **Category / Severity / Confidence:** Functional / **Low** / Potential: needs the console's list of states and its 404 behaviour, which are not in the repository.
- **Location:** `groups/GroupService.java:394-411` (`mirror`), `:1910-1922` (`refreshRequests`), `:1927` (`consoleKnowsGroup`).
- **What happens:**
  - Only `completed`, `rejected`, `failed` and `cancelled` close a request. Any other final state the console may have (expired, withdrawn, denied, closed) is mirrored as text and the request stays open: it counts toward the requester's 25, blocks asking again for that group, and cannot be withdrawn here.
  - A 404 for a request is trusted once the console "knows the group". If the console answers 404 for requests the current token may not read (a rotated token with another scope, a restored console database) while group lookups still succeed, each run cancels up to 200 open requests.
- **Code excerpt:**
  ```java
  default -> {
    AccessRequests.Request m = remote.state().equals(r.governanceState()) ? r : requests.mirror(r.id(), remote.state());
    yield m == null ? r : m;
  }
  ```
- **Recommended fix:** agree the full list of states with the console's owners and close on every final one; close a governed request that has been open longer than a configured time; cancel on 404 only after the same request answered 404 on two runs, and log the count.
- **Effort / Regression risk:** S / Low.
- **Regression test:** a stub answering `expired`: the request must close. A stub answering 404 for every request and 200 for lookups: nothing is cancelled on the first run.
- **Evidence:** code read.
- **Lead verification:** Depends on the console's contract, which is not in the repository.

#### P2-GRP-14: An unreadable `GOVERNANCE_TOKEN_FILE` makes every group page fail with 500, including directories that are not governed

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap (the same at `5792c26`; GRP-20 changed how the file is cached, not this).
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): an unreadable `GOVERNANCE_TOKEN_FILE` is no longer "no token" and no longer an exception on a page: the last token read is used; with none ever read, governed groups show as not taking requests (403 with that sentence on a request) and every other group page works. The plan's 502 was not chosen: nothing was sent to the console. Tests: `GovernedRequestsTest.aTokenFileThatCantBeReadFailsNoGroupPage`, `GovernancePropertiesTest.anUnreadableTokenFileIsNotTheSameAsNoToken`.
- **Category / Severity / Confidence:** Reliability / **Low** / Confirmed by code analysis (not run).
- **Location:** `groups/GovernanceProperties.java:69-88` (`token`), `:192-197` (`systemFor`), `:148` (`enabled`).
- **What happens:** `token()` throws `UncheckedIOException` when the file can't be read. `systemFor()` calls it before looking at the directory, and `GroupService` calls `systemFor()` for the list, the detail and each request.
- **Code excerpt:**
  ```java
  if (url == null || url.isBlank() || token() == null) return null;
  Map<String, String> map = systemMap();
  ```
- **Recommended fix:** look the directory up in the map first, so ungoverned directories never read the token; for a governed one, treat an unreadable file as "the console can't be reached" (502 on request, groups shown as not requestable) and log it once a minute. Keep the last token that was read while the file is briefly unreadable.
- **Effort / Regression risk:** S / Low.
- **Regression test:** point the setting at a missing file: `GET /api/groups` answers 200 for an ungoverned directory.
- **Evidence:** code read.
- **Lead verification:** Code analysis by the reviewer; not run.

#### P2-INF-06: Every released build calls itself 0.1.0, in `/api/info` and in each audit event

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap.
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): the build-info goal is given the release's version (`-Drelease.version`, `0.0.0-dev` otherwise); the image build (`ARG VERSION`) and the package build pass it; `InfoController` reads `BuildProperties` as the audit log does, so `/api/info` and audit events agree. `BuildVersionTest` asserts both, with and without the property. The project version itself is unchanged, so file names are. Installations see a new value where `0.1.0` stood: the upgrade notes say so.
- **Category / Severity / Confidence:** Correctness (traceability) / Low / Confirmed (code and the built
  `build-info.properties`).
- **Location:** `backend/src/main/java/com/winllc/dsp/web/InfoController.java`,
  `backend/src/main/java/com/winllc/dsp/audit/AuditLog.java`, `backend/pom.xml` (`<version>0.1.0</version>`),
  `backend/Dockerfile` (`RUN mvn -q -B package -DskipTests`; `ARG VERSION=0.1.0` is a label only).
- **What happens:** Releases are tagged `v0.0.1` to `v0.0.15`, and CI gives the tag's version to the
  images, the chart and the bundle. The jar inside is always built from the POM's fixed `0.1.0`: nothing
  passes the release version to Maven. `/api/info` returns a hard-coded constant, and each audit event's
  `version` field (shown on the audit page as "Product ... version") comes from `BuildProperties`.
- **Root cause:** The version lives in three unrelated places (POM, constant, tag) and only the tag moves.
- **Impact:** An audit record cannot tell which release wrote it, and support cannot confirm the running
  release from the application. For a product whose audit records are evidence, the `version` field is
  wrong in every event of every release so far. The release is still visible outside the application
  (image tag, package `VERSION` file, the chart's `app.kubernetes.io/version` label).
- **Code excerpt:**
  ```java
  // InfoController
  public static final String VERSION = "0.1.0";
  // AuditLog
  this.version = b != null && b.getVersion() != null ? b.getVersion() : "dev";
  ```
- **Recommended fix:** One source: make the POM version a property (`<version>${revision}</version>`
  with `<revision>0.0.0-dev</revision>`), add `ARG VERSION` to the build stage and run
  `mvn -Drevision=$VERSION package`, pass `VERSION` as a build argument in the CI image step (the
  bundle version is already computed there), and have `InfoController` read `BuildProperties` like
  `AuditLog` does. The `build-info` time must stay as it is (the POM comment says licence maintenance is
  checked against it).
- **Effort / regression risk:** S / low. The build argument changes the layer cache key of the Maven
  build only when the version changes.
- **Regression test:** CI image job: `curl -s http://localhost:8080/api/info` must contain the bundle
  version; unit test that `InfoController` returns `BuildProperties.getVersion()`.
- **Evidence:** `backend/target/classes/META-INF/build-info.properties` has `build.version=0.1.0`;
  `git grep -n "0\.1\.0"` finds the constant, the POM, the three `package.json` files and the Dockerfile
  default; the CI image step passes only `REVISION` and `PACKAGES_REFRESH` as build arguments.

---
- **Lead verification:** Seen by the lead: `InfoController.VERSION = "0.1.0"` and the POM's `<version>0.1.0</version>`; the built `build-info.properties` is the reviewer's evidence.

#### P2-INF-09: The chart cannot be installed with `ldap.url` given as a list, the form its own comments and schema offer

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap (`NOTES.txt` last changed before `5792c26`).
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): `NOTES.txt` joins `ldap.url` with the helper the ConfigMap uses before testing and printing it; `ci/failover-list-values.yaml` gives the address as a list, and CI lints and renders every file there.
- **Category / Severity / Confidence:** Correctness (deployment) / Low / Confirmed (probe 2).
- **Location:** `deploy/helm/directory-services-portal/templates/NOTES.txt`.
- **What happens:** `values.yaml` says `ldap.url` is "a list, or a string", the schema allows an array,
  and the ConfigMap joins it correctly. `NOTES.txt` calls `contains "example.com" $v.ldap.url`, which
  needs a string, so rendering fails.
- **Root cause:** `NOTES.txt` treats the value as a string while every other template goes through
  `dsp.joinComma`; no CI values file uses the list form.
- **Impact:** `helm install`/`upgrade` with the documented failover list fails with a template type error
  that does not name the value's form as the cause. No `ci/*.yaml` uses a list, so CI does not see it.
- **Code excerpt:**
  ```gotemplate
  {{- else if contains "example.com" $v.ldap.url }}
     NOTE: ldap.url is still the example ({{ $v.ldap.url }}). ...
  ```
- **Recommended fix:** Use the helper the ConfigMap uses: `{{- $url := include "dsp.joinComma" $v.ldap.url }}`
  and test and print `$url`. Add a `ci/` values file with a two-element list (and one with
  `directories:`), since CI lints every file there.
- **Effort / regression risk:** S / none.
- **Regression test:** the new `ci/failover-list-values.yaml` in the existing lint and template loop.
- **Evidence:** `Error: template: directory-services-portal/templates/NOTES.txt:52:37: executing ... at <$v.ldap.url>: wrong type for value; expected string; got []interface {}`.

---
- **Lead verification:** Seen by the lead: `NOTES.txt:52` calls `contains "example.com" $v.ldap.url`. The render error is the reviewer's.

#### P2-INF-10: Generated secrets are drawn again for the checksum annotations, so the first upgrade restarts both workloads for nothing

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S–M. New.
- **Status:** new.
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): the generated proxy secret and secrets key are drawn once per render (`dsp.generatedOnce`) and every template reads that value, so the checksum annotations describe the Secret that is rendered. CI's step compares the hash of the rendered secret with the annotation; it fails with the helper's memo switched off. **Not verified on a cluster:** `helm template` cannot look up a stored secret, so the upgrade path (the stored value is found and reused) was read, not run.
- **Category / Severity / Confidence:** Availability (deployment) / Low / Confirmed for the render
  (probe 4), High confidence for an install (needs a cluster for `lookup`).
- **Location:** `templates/_helpers.tpl` (`dsp.x509ProxySecretValue`, `dsp.secretsKeyValue`),
  `templates/api-deployment.yaml` (`checksum/secret`), `templates/web-deployment.yaml` (`checksum/x509-proxy`),
  `templates/secret.yaml`.
- **What happens:** When no stored value exists yet, the helpers generate one (`randAlphaNum 64`,
  `randBytes 32`). Helm evaluates a helper anew at each `include`: the Secret gets one random value, and
  each checksum annotation is computed over another. The annotations of the first revision therefore do
  not describe the stored Secret. On the next `helm upgrade` the helpers read the stored value (`lookup`),
  the checksums change, and both Deployments roll although nothing changed.
- **Root cause:** A helper that calls `randAlphaNum`/`randBytes` is not a value: each `include` runs it
  again, and `lookup` returns nothing until the Secret exists.
- **Impact:** One unexpected restart on the first upgrade after install (and after the first upgrade
  that generates a value). With the default single replica and `Recreate`, that is an API outage and the
  loss of all in-memory sessions for a change that needed no restart. It is also why
  `helm template`/Argo CD output is never stable while a value is generated.
- **Code excerpt:**
  ```yaml
  # secret.yaml
  proxy-secret: {{ include "dsp.x509ProxySecretValue" . | quote }}
  # web-deployment.yaml
  checksum/x509-proxy: {{ include "dsp.x509ProxySecretValue" . | sha256sum }}
  # api-deployment.yaml
  checksum/secret: {{ include (print $.Template.BasePath "/secret.yaml") . | sha256sum }}
  ```
- **Recommended fix:** Do not hash generated material. Compute the checksums over the inputs the operator
  controls (the values that feed the Secret), and for generated keys hash only "generated: yes/no" or the
  looked-up value when one exists. Alternatively generate once per render by storing the value in
  `$.Values` scratch space (`set .Values "_generated" ...`) at the top of one template and reading it
  everywhere.
- **Effort / regression risk:** S-M / low; test on a real cluster because `lookup` is empty in `helm template`.
- **Regression test:** On kind in CI: `helm install`, then `helm upgrade` with identical values;
  `kubectl rollout history` must show one revision per Deployment.
- **Evidence:** Probe 4: SHA-256 of the rendered `proxy-secret` begins `7c68082c`, the annotation
  `checksum/x509-proxy` begins `546b0e1d`.

---
- **Lead verification:** Reviewer's render; an install needs a cluster.

#### P2-INF-12: Native package: settings in `portal.env` that do nothing, a smaller header limit than the container, and an installer that overwrites the site and reports success on a broken one

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort M. Fix incomplete (Batch N native package); installer points are a first-pass gap.
- **Status:** fix incomplete for the Batch N native-package work (the drift it repaired has siblings);
  the installer points are a first-pass gap.
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): `install.sh` writes the nginx site from the packaged file and `portal.env` on every run: `MAX_BODY_SIZE` and `ENS_CSP_REPORT_ONLY` now take effect, `WEB_SIGN_IN_LIMIT_PER_MINUTE` and `WEB_SSO_LIMIT_PER_MINUTE` are new, and the site takes 32 KB request headers like the containers. A site that differs from the installed one is kept as `nginx-site.previous`; when `nginx -t` refuses the new one, the previous site is put back (or none is left), nginx is not reloaded and the installer ends with an error. On an upgrade with `--start` the API is stopped, its data, license directory and settings are archived for root only under `/var/backups/directory-services-portal`, the previous jar is kept, and the API is started again if the run ends early. An unknown option is refused. `scripts/test-native-install.sh` (49 checks, run by CI) passes on the new package and fails 32 checks on the previous installer. Through nginx: a 16 KB cookie got 400 before and 200 now; a 6 MB upload with `MAX_BODY_SIZE=20m` got 413 before and is passed on now. Tested with stand-ins for `systemctl` and the host's `nginx.conf`, not on a host with systemd. **Follow-up `1925291` (independent review):** the site is built and every setting checked before anything is stopped or replaced (a refused setting used to end the run with the new version started behind the old site); settings are read without a carriage return and `ENS_CSP_REPORT_ONLY` as the API reads it; the upgrade archive also takes what a linked data directory points to and the directories `portal.env` moves things to, and lists what it holds; a site changed by hand is kept as `nginx-site.edited-<time>`, which later runs leave alone; nginx is restarted when the listening address changes (a reload kept the old address and reported success: reproduced with nginx 1.24). The test now runs 70 checks, 15 of which fail on `bf5dcdc`.
- **Category / Severity / Confidence:** Deployment correctness / Low / Confirmed (probe 11 and code).
- **Location:** `scripts/package.sh` (native site and `portal.env` generation),
  `deploy/package/native/install.sh`, `deploy/package/native/README.md`.
- **What happens:**
  1. `portal.env` is cut from the Docker `env.template`, so it offers `MAX_BODY_SIZE=5m` ("Raise
     MAX_BODY_SIZE (the web tier's upload limit, e.g. 10m) with IMPORT_MAX_BYTES") and
     `ENS_CSP_REPORT_ONLY` for the "web tier and API". The native site is generated with fixed values
     (`client_max_body_size 5m`, the enforcing CSP header name, a sign-in limit of 60), and `install.sh`
     reads only `PUBLIC_HOST`, `WEB_TRUSTED_PROXIES` and `NGINX_LISTEN`. Raising `IMPORT_MAX_BYTES` and
     `MAX_BODY_SIZE` as the file says leaves nginx at 5 MB; `ENS_CSP_REPORT_ONLY=true` changes the API's
     header but nginx replaces it with the enforcing one.
  2. The documented way to change those is to edit the installed site (`README.md`: "edit it there"; the
     remediation log: "editing the two `limit_req` lines of the installed site"). `install.sh` reinstalls
     the site file on every run, and the README tells operators to run it again for upgrades and for any
     change to the three settings it does read. The edits are lost without notice.
  3. The container's `nginx.conf` sets `large_client_header_buffers 4 32k` to match the API's 32 KB
     (`MAX_HTTP_REQUEST_HEADER_SIZE`); the native site does not, so a stock nginx refuses a request whose
     Cookie header exceeds 8 KB with `400`.
  4. If `nginx -t` fails after the site is installed, `install.sh` prints a hint, then prints "nginx
     serves the portal on ..." and exits 0. A broken site file stays in `/etc/nginx`, where the next
     unrelated `nginx -s reload` or restart fails for every site on the host.
  5. Upgrades replace the jar in place with no copy of the previous one, no data backup and no rollback
     note, while the main README advises a backup of `DATA_DIR` before an upgrade and the Docker
     `upgrade.sh` takes one.
- **Root cause:** The native site is produced by a `sed` pipeline at packaging time, with constants where
  the container entrypoint substitutes settings at start, and `portal.env` is cut from the Docker
  template without removing what only the container reads. `install.sh` treats the site as its own file
  while the documentation treats it as the operator's.
- **Impact:** Operators change a documented setting and nothing happens (uploads above 5 MB keep failing
  at nginx; the CSP escape hatch does not reach browsers); manual fixes vanish at the next upgrade;
  requests with large cookies fail only in this package; a failed installation looks successful; and an
  upgrade that goes wrong has no prepared way back.
- **Code excerpt:**
  ```bash
  # scripts/package.sh
  -e 's|\${DSP_MAX_BODY_SIZE}|5m|' \
  -e 's|^\${DSP_SIGN_IN_ZONE}$|limit_req_zone $binary_remote_addr zone=dsp_sign_in:10m rate=60r/m;|' \
  # deploy/package/native/install.sh
  install -m 644 api/directory-services-portal.jar "$PREFIX/api/"
  install -m 644 nginx/directory-services-portal.conf "$conf"
  nginx -t >/dev/null 2>&1 && systemctl reload nginx 2>/dev/null || say "Check the nginx configuration ($conf): nginx -t"
  say "nginx serves the portal on $listen ($conf)"
  ```
- **Recommended fix:** Have `install.sh` render the site from `portal.env` the way the container
  entrypoint does (`MAX_BODY_SIZE`, `ENS_CSP_REPORT_ONLY`, `WEB_SIGN_IN_LIMIT_PER_MINUTE`, with the same
  validation), add `large_client_header_buffers 4 32k;` to the native server block, keep the previous
  site as `*.bak` and restore it when `nginx -t` fails (exit non-zero), and keep the previous jar
  (`directory-services-portal.jar.previous`) with a one-line rollback note. Better still, generate both
  the container template and the native site from one source so they cannot drift a third time, and
  compare the two rendered files in CI. Remove from the native `portal.env` whatever still has no effect.
- **Effort / regression risk:** M / low.
- **Regression test:** CI already renders the native site; add `nginx -t` on it plus a diff of its
  directives against the container render (allowing the known differences), and a test that
  `MAX_BODY_SIZE=10m` in `portal.env` yields `client_max_body_size 10m`.
- **Evidence:** Probe 11: Cookie of 7,000 bytes accepted, 9,000 / 12,000 / 20,000 bytes `400`; probe 10:
  the container accepts a 20 kB Cookie. The rendered native site contains `client_max_body_size 5m;`
  and no `large_client_header_buffers`.

---
- **Lead verification:** Reviewer's probe with a local nginx; not re-run.

#### P2-INF-13: The pre-upgrade backup archives a live data directory: it aborts when a file changes, and is not a point-in-time copy when it does not

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. First-pass gap.
- **Status:** first-pass gap (the backup code, commit `7a71d89`, is older than `5792c26`; the first pass
  did not review `deploy/package`).
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc` and `1925291`): `portal.sh backup --stop` stops the API for the copy and starts it again; the archives are written under `umask 077`, to a temporary name first, and tar's exit status decides; the license volume is archived next to the data (`<file>.license.tar.gz`) and `restore` offers it. Without `--stop` the backup is still a live copy and fails with a pointer to `--stop` when a file changes. `upgrade.sh` takes its backup with the API stopped and, if it ends before the new version is started, puts `.env` back and starts the previous version. `scripts/test-package-backup.sh` (34 checks with a stand-in engine, run by CI) passes on the new scripts and fails 19 checks on the previous ones, among them the finding itself: an upgrade whose live backup read a changing file ended with exit 0. CI's Podman job backs up with `--stop` on a real engine. **Not run against an engine here.** The upgrade's downtime now starts at the copy. **Follow-up `1925291` (independent review):** `upgrade.sh` fetches images that are not on the host before the API is stopped, and after a failed start goes back only while no API container of the new image exists (the old version is never started over data the new one may have changed); `restore` replaces the license volume only with `--with-license` or a yes typed on a terminal, so a piped `yes` replaces the data alone as before; both scripts print their whole help. The test now runs 54 checks, 13 of which fail on `bf5dcdc`.
- **Category / Severity / Confidence:** Reliability (backup) / Low / Confirmed for the tar behaviour
  (probe 12, GNU tar 1.35 on the host; the image's tar was not run); Potential for restore consistency.
- **Location:** `deploy/package/docker/portal.sh` (`backup`), `deploy/package/docker/upgrade.sh`
  ("Back up the data with the running version").
- **What happens:** `upgrade.sh` runs `./portal.sh backup` while the old API is still serving.
  `portal.sh` (under `set -euo pipefail`) runs `tar -cf - -C /data .` in a second container on the same
  volume. GNU tar exits 1 when a file changes while it is read ("file changed as we read it"), and the
  audit store appends to the current month's file on every audited request. The pipeline then fails, the
  `.part` file is removed, and `upgrade.sh` stops.
- **Root cause:** A file-level copy of a directory that a running process writes, taken with a tool that
  (rightly) reports files that changed under it, inside a script that stops on any non-zero status.
- **Impact:** On a portal in use the upgrade fails at the backup, intermittently, with a tar warning; the
  quick way out is `--no-backup`, which removes the safety net. When no file happens to change during
  the read, the archive is still taken file by file from a moving directory (audit chain file and its
  head, configuration, webhook outbox), so a restore may not be self-consistent. Also: the archive is
  created with the default umask although it holds what the README calls sensitive (`webhooks.json` with
  signing secrets, token hashes, the audit trail); the license volume (installation id, license) is not
  in it; the database is not in it (the script warns about that one).
- **Code excerpt:**
  ```bash
  dc run --rm --no-deps -T --entrypoint tar api -cf - -C /data . | gzip > "$file.part"
  mv -f "$file.part" "$file"
  ```
- **Recommended fix:** For the upgrade, stop the API first (it is about to be replaced anyway), then
  archive, then start the new version: a quiescent copy. For the standalone `backup` command either do
  the same behind a flag or ask the API for a consistent snapshot. Create the archive with `umask 077`.
  Include the license volume (or say plainly that the installation id must be kept separately). Do not
  mask tar's exit status with `--warning=no-file-changed`: that would hide the inconsistency.
- **Effort / regression risk:** S / the upgrade's downtime starts a few seconds earlier.
- **Regression test:** CI package job: start a loop of sign-ins, run `./portal.sh backup`, expect exit 0
  and an archive that `./portal.sh restore` accepts and the API starts from.
- **Evidence:** Probe 12 output: `tar: ./audit/audit-2026-12.jsonl: file changed as we read it`,
  `pipeline exit status with pipefail: 1`. CI's backup test runs on an idle portal.
  **Not verified:** how the API reacts on start to an audit chain and head captured at different moments
  (backend slice).

---
- **Lead verification:** Reviewer's probe with GNU tar on this machine; the image's tar was not run.

#### P2-INF-21: A jar built with the Maven wrapper records 1 February 1980 as its build time, the date perpetual licenses' maintenance is checked against

- **Classification (lead):** severity **Low**, confidence **Confirmed** for builds made with the wrapper. Released container images are built with the builder image's Maven 3.9 and, as far as could be established without running one, are not affected. Effort S. Found while implementing Batch P2-F (2026-12-23), not by the second-pass review.
- **Status:** new (it arrived with the wrapper's move to Maven 3.10; the first pass did not look at the build time).
- **Remediation:** **Fixed in Batch P2-F** (`bf5dcdc`): the build-info goal is given the time outright (`<time>${maven.build.timestamp}</time>`, with the timestamp format set to an ISO-8601 instant in UTC), so it no longer depends on what the Maven version makes of `project.build.outputTimestamp`. `BuildVersionTest.theBuildTimeIsWhenTheBuildRan` fails on a date before 2026 or in the future. Run here: `build.time=2026-12-23T07:27:56Z` with the wrapper's Maven.
- **Category / Severity / Confidence:** Correctness (licensing, build) / Low / Confirmed by building with both Maven versions.
- **Location:** `backend/pom.xml` (the `build-info` execution of `spring-boot-maven-plugin`, without a `time` parameter before the fix); `backend/.mvn/wrapper/maven-wrapper.properties` (Maven 3.10.0); `backend/src/main/java/com/winllc/dsp/license/LicensingConfiguration.java` (`releaseDate()` reads `BuildProperties.getTime()`).
- **What happens:** `META-INF/build-info.properties` carries `build.time`. The goal's default for it is `project.build.outputTimestamp`. Maven 3.10.0, which the wrapper downloads, gives that property a fixed value for reproducible archives, so the jar says it was built on 1980-02-01. `LicensingConfiguration` hands that time to the license library as the release date, and the POM's own comment says a perpetual license's maintenance is checked against it. A release dated 1980 lies before the end of every maintenance period, so the check passes whatever the license says.
- **Root cause:** the build time was left to a default whose meaning changed with the Maven version; nothing asserted it.
- **Conditions:** the jar is built with Maven 3.10 (the wrapper: `./mvnw`, `npm run build`, `scripts/package.sh` without ready-made images). With Maven 3.9.11 the same configuration records the real time.
- **Affected path:** build → `build-info.properties` → `BuildProperties` → `LicensingConfiguration.releaseDate()` → the license library's maintenance check; the release date is also written to the log at start.
- **Impact:** for the vendor, not for an installation: a build made this way runs under a perpetual license whose maintenance has ended. CI builds the API image with the builder image's own `mvn`, and the native package takes its jar from that image. That image's configuration, read from Red Hat's registry for the pinned digest, says `MAVEN_VERSION=3.9` (the patch level is not given). With Maven 3.9.11 the build time was real here, so the releases so far most likely carry a real build time and the defect was latent, waiting for the builder image to move to a newer Maven; a jar built with the wrapper (a developer's build, or a package built outside CI) had the 1980 date. **The build time inside a released image was not read** (no container engine here).
- **Under load:** not load dependent.
- **Existing code (before the fix):**
  ```xml
  <execution>
    <goals>
      <goal>build-info</goal>
    </goals>
  </execution>
  ```
- **Recommended remediation / proposed change:** state the time in the goal's configuration and assert it in a test (done). For the releases already shipped: read `build.time` from a released image (`unzip -p app.jar META-INF/build-info.properties` in the image) to learn whether any carries 1980.
- **Effort / regression risk:** S / low. The jar is no longer byte-for-byte reproducible in this one file, which it was not before Maven 3.10 either.
- **Regression test:** `BuildVersionTest.theBuildTimeIsWhenTheBuildRan`.
- **Evidence:** on this machine, with the POM of the commit before the batch: `./mvnw … spring-boot-maven-plugin:build-info` (Maven 3.10.0) wrote `build.time=1980-02-01T00:00:00Z`; the same goal with Maven 3.9.11 wrote the time of the run.

---
- **Lead verification:** Reproduced by the lead with both Maven versions on 2026-12-23. The builder image's Maven version (3.9) was read from the image's configuration in the registry on 2026-12-23, after the independent review reported it; the build time inside a released image was not checked.

#### P2-GRP-18: The end of one membership is handled by two replicas when a run of the job outlasts its lock: audited, counted and sent to webhooks twice

- **Classification (lead):** severity **Low**, confidence **Confirmed** (two replicas made to act at the same moment, in a test). Effort S. Found while implementing Batch P2-J (2026-12-23) by the test written for gap 3 of P2-TEST-13, not by the second-pass review.
- **Status:** first-pass gap. P2-GRP-16 had noted that the group jobs run once per replica per period; it did not look at two runs overlapping.
- **Remediation:** **Fixed in Batch P2-J** (`003bd83`): with the shared database each record is acted on under a lock of its own (`Cluster.runExclusively`, a PostgreSQL advisory lock taken with `pg_try_advisory_xact_lock` in a transaction on a connection of its own; `MembershipExpiries.exclusively` names it after the definition, group and member). A replica that does not get the lock leaves the record to the one that has it. The one that gets it afterwards reads the record again, as `expire` always did, finds it gone and does nothing. **What the fix does not cover:** the lock's connection is idle in a transaction while the directory is written to; the database ends such a session after `idle_in_transaction_session_timeout` (twice the statement timeout: 60 s with the defaults), and a removal that takes longer runs on without the lock, as before the fix. One more pooled connection is in use for each record being acted on (one at a time per replica). Without the shared database there is one server and nothing changed.
- **Category / Severity / Confidence:** Concurrency, multi-instance (groups) / Low / Confirmed by test.
- **Location:** `backend/src/main/java/com/winllc/dsp/groups/GroupAccessJobs.java:73` (`cluster.runLocked("group-membership-expiry", Duration.ofMinutes(30), Duration.ofMinutes(1), …)`); `groups/GroupService.java` (`expireMemberships`, `expire`); after the fix also `cluster/Cluster.java:100` (`runExclusively`) and `groups/MembershipExpiries.java:371` (`exclusively`).
- **What happens:** the job that ends memberships past their end date runs on every replica and is kept to one replica at a time by a cluster lock that is held for at most 30 minutes. A run that takes longer (a slow directory, many records, each removal a write) loses the lock while it works, and the next replica's run starts beside it. Both read the same due record. `expire` reads the record once more before it acts, but both replicas do that before either has removed it. Both then remove the member (the directory accepts the removal of a value that has just gone), both write `group.membership-expired` and the entry's `entry.update`, both count it, and both hand the change to the webhooks.
- **Root cause:** the job's lock has a time limit, and nothing below it kept two replicas from acting on one record.
- **Conditions:** the shared database with two or more API replicas, and a run of the job that lasts longer than 30 minutes; or, in general, any two runs that overlap.
- **Affected path:** `GroupAccessJobs` (scheduled) → `GroupService.expireMemberships` → `expire` → `Memberships.change` → the directory; the audit log; the webhook outbox.
- **Impact:** no wrong membership: the member is removed, once in effect. The record of it is doubled: two audit events for one end, a count of 2 where 1 membership ended, and two webhook events, which a receiver that acts on each event (a ticket, a mail) repeats.
- **Under load:** more likely the more records are due at once and the slower the directory, since both lengthen a run; with a run inside 30 minutes it does not happen.
- **Existing code (before the fix):**
  ```java
  if (!due || (x.lastAttempt() != null && Instant.parse(x.lastAttempt()).isAfter(now.minus(EXPIRY_RETRY)))) continue;
  Expired outcome = expire(def, field, x, now);
  if (outcome == Expired.REMOVED) removed++;
  ```
- **Recommended remediation / proposed change:** a lock per record under the job's lock (done). An alternative, a version column on the record with a conditional delete before the directory write, would also need the directory write to be undone when the delete loses; the lock is the smaller change.
- **Effort / regression risk:** S / low. A record whose lock another replica holds is skipped for this run and is seen again at the next.
- **Regression tests:** `SharedGroupAccessTest.aMembershipEndsOnceWhenBothReplicasRunTheJobAtTheSameMoment` (two replicas released together by a barrier: one removal, one audit event; it failed before the fix, which is how the defect was found) and `.workOnOneRecordIsDoneByOneReplicaAtATime` (the lock itself: the second replica is refused while the first works, and gets it afterwards).
- **Evidence:** the first of the two tests, run against the code before the fix, counted 2 where 1 was expected.

---
- **Lead verification:** Found and reproduced by the lead on 2026-12-23 with two replicas on one PostgreSQL 16 database. A real run longer than 30 minutes was not produced; the test releases two runs at the same moment instead.

#### P2-FEP-19: Six pages scroll sideways in a window 320 CSS pixels wide (WCAG 1.4.10, reflow)

- **Classification (lead):** severity **Low**, confidence **Confirmed** in Chromium. Effort S. Found while implementing Batch P2-J (2026-12-23) by the accessibility suite's new run at 320 pixels (P2-TEST-12), not by the second-pass review.
- **Status:** first-pass gap. The accessibility self-audit already said that reflow at 320 CSS pixels had not been verified.
- **Remediation:** **Fixed in Batch P2-J** (`f86ead6`): four style changes in `web/src/styles/app.css`, one per cause (below). The accessibility suite checks every page, dialog and message it visits for sideways scrolling, in all three of its runs, and no longer carries a list of known exceptions. Run against the stylesheet from before the fix, nine checks of the 320 pixel run fail on these six pages (a tenth, which follows one of them in the same test, is not reached); with it, all 141 tests pass.
- **Category / Severity / Confidence:** Frontend, accessibility (layout) / Low / Confirmed by measurement (`document.documentElement.scrollWidth` against `clientWidth`).
- **Location:** `web/src/styles/app.css`: `.identity-grid`, `.table-wrap`, `.form-grid` inside `@media (max-width: 700px)`, `.add-grant-actions`. Pages: `pages/MyProfilePage.tsx`, `pages/GroupsPage.tsx` (requests to review, and a group's requests under two dialogs), `pages/SponsoredPage.tsx`, `pages/admin/DefinitionEditorPage.tsx`, `pages/admin/PermissionsPage.tsx`.
- **What happens:** at 320 CSS pixels, the width WCAG 1.4.10 names (a 1280 pixel window zoomed to 400 %), the page itself is wider than the window on six pages and has to be scrolled sideways to be read. Measured widths of the content before the fix: My profile 412 px (402 px for a user without administration), requests to review 734 px, a group's requests 678 px, sponsored entries 393 px, a directory definition 401 to 403 px, permissions 349 px. Four causes:
  1. The card about the signed-in user (`.identity-grid`) gave its value column the width of the longest unbroken value, a DN or an address.
  2. The hidden "Actions" heading of a table's last column (`.sr-only`, absolutely positioned) was positioned against the page and not against the table's scroll box, so a table that scrolls in its own box still widened the page by its full width.
  3. Below 700 px the form grid has one column of `1fr`, which is never narrower than its widest field: the Base DN field with its Browse button.
  4. On the permissions page the access level and "Grant access" stayed on one line.
- **Root cause:** layouts written for the desktop width and for a phone in portrait at about 375 px, with nothing that measured them at 320 px.
- **Conditions:** a window 320 CSS pixels wide: a small phone, or a desktop browser zoomed to 400 %.
- **Affected path:** rendering only; no request is involved.
- **Impact:** people who read at high zoom have to scroll in two directions on these pages; on My profile the values were pushed out of view. Nothing is unreachable.
- **Under load:** not load dependent.
- **Existing code (before the fix):**
  ```css
  .identity-grid { display: grid; grid-template-columns: max-content 1fr; gap: 6px 18px; align-items: start; }
  @media (max-width: 700px) { .form-grid { grid-template-columns: 1fr; } }
  ```
- **Recommended remediation / proposed change (done):** (1) the value column may be narrower than its content, values break where they must, and below 560 px each label stands above its value; (2) the table's scroll box is the containing block of what is positioned inside it (`position: relative`); (3) `minmax(0, 1fr)` for the single column; (4) the two controls wrap.
- **Effort / regression risk:** S / low. The profile card was looked at at 320 px (each label above its value) and at 600 px (as before; the change applies below 560 px), and the page does not scroll sideways at 320, 480, 600 and 1280 px. Making `.table-wrap` the containing block changes only what was positioned against the page from inside a table: the hidden headings, and the invisible checkbox of a toggle. Pop-up lists have a positioned parent of their own and are where they were.
- **Regression test:** the reflow check in `web/e2e/a11y.spec.ts` (`checkReflow`), run for every check of the `narrow` project.
- **Evidence:** the 320 pixel run with the stylesheet of the commit before the fix: 38 of 47 tests pass, 9 fail with "the page scrolls sideways (… px of content in a 320px window)"; with the fix 47 of 47.

---
- **Lead verification:** Measured and fixed by the lead on 2026-12-23 in Chromium, with screenshots of the profile card at four widths. Not checked in another browser, on a phone, or with text-only zoom. The pages and states the suite does not visit were not measured.

#### P2-JOB-06: One entry more than the scan limit is analysed, so counts, the "Only the first N" warning and the analysis summaries disagree at the limit

- **Classification (lead):** severity **Low**, confidence **Confirmed (reviewer's run)**, effort S. First-pass gap.
- **Status:** first-pass gap (the `max + 1` scan is older than `5792c26`; MET-13 changed the number in the warning, not the count).
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): `DataSources.scan` counts the entries it hands on and stops at the limit, so a source of exactly the limit is read whole and not marked as cut, and one entry more is. Test: in `ScanLimitTest`.
- **Category / Severity / Confidence:** functional correctness at a boundary / **Low** / **Confirmed**, end to end with the limit set to 5.
- **Location:** `service/DataSources.java:178` and `:198-201` (`scan`); `metrics/MetricEngine.java:224`; `analysis/AnalysisService.java:569` and `:661-663`.
- **What happens:** `scan` asks the directory for `max + 1` entries "to leave room for the base entry". When the base entry is not among the results (a one-level definition, or a base entry the filter does not match), the consumer receives `max + 1` real entries, while the result says `min(delivered, max)`.
  - A directory of exactly `max + 1` entries is analysed completely, yet reported as truncated: "Only the first 100000 entries were analysed" beside a total of 100,001.
  - A larger directory shows a total of 100,001 with the same warning.
  - A quality analysis reports `entries: max` but counts findings over `max + 1` entries, so `entriesWithIssues` can exceed `entries` and `cleanShare` becomes negative.
  - A comparison reports `keyed: 6` of `entries: 5`.
- **Root cause:** the extra entry requested for the base entry is passed on when there is no base entry to skip.
- **Impact:** wrong by one at the limit, and one false truncation warning for a directory of exactly limit + 1 entries. No growth.
- **Code excerpt** (`DataSources.java:198-201`):
  ```java
    int delivered = r.entries() - skipped[0];
    if (!r.truncated()) sizes.put(sizeKey, delivered);
    // max + 1 was requested to leave room for the base entry; trim back to max.
    return new LdapDirectory.ScanResult(Math.min(delivered, max), r.truncated() || delivered > max);
  ```
- **Recommended fix:** in the consumer wrapper, count the entries passed on and stop passing them at `max` (the one after it only sets "truncated"). `delivered > max` then means that an entry really was left out.
- **Effort / regression risk:** S / Low.
- **Regression test:** a one-level definition with `max + 1` and `max + 2` entries: total equals `max`, truncated is true in both, and the quality summary never has `entriesWithIssues > entries`.
- **Evidence:** session 3 (limit 5). Groups (6 entries): `total= 6 truncated= True warnings= ['Only the first 5 entries were analysed']`, all six names listed. Staff (8 entries): `total= 6`, same warning. Quality analysis over Staff: `{'entries': 5, 'entriesWithIssues': 6, 'issues': 6, ..., 'cleanShare': -0.2}`.
- **Lead verification:** Not re-run by the lead.

#### P2-JOB-07: Deleting a saved analysis while its run is in progress leaves its stored result behind for good

- **Classification (lead):** severity **Low**, confidence **Confirmed (reviewer's run)**, effort S. First-pass gap.
- **Status:** first-pass gap (code older than `5792c26`).
- **Remediation:** **Fixed in Batch P2-D** (`82b3e05`): deleting an analysis cancels its runs: `JobService.cancelTarget` on this replica and, through the shared job table, on the others (`JobMirror.requestCancelOf`), then removes the stored result. A run checks for cancellation before it saves, and after saving looks whether the analysis still exists; if not, it removes the result and fails with "The analysis was deleted while it ran; its result was not kept". Tests: `AnalysisRunsTest` (two cases), `SharedStoreTest.aTargetsRunsAreCancelledOnTheReplicaThatRunsThem`.
- **Category / Severity / Confidence:** data left behind (directory data on disk or in the shared database) / **Low** / **Confirmed**, end to end.
- **Location:** `web/AdminAnalysisController.java:159-170` (`delete`) and `:189-205` (`run`).
- **What happens:** `delete` removes the definition and its stored result, but not the run. The run's work captured the definition when it was requested; when it finishes it saves the result under the deleted id and updates nothing else (the `replaceAll` finds no analysis). The job reports "succeeded". Nothing lists or removes results without a definition, and the ids are random, so the file (`analysis-results/<id>.json`) or shared document stays until someone removes it by hand.
- **Root cause:** the run does not check that the analysis still exists, in its saved version, before it stores the result; the delete does not cancel the runs of its target.
- **Impact:** up to tens of megabytes of findings (DNs and attribute values) per occurrence, outside any retention. The related case is handled: an analysis edited during its run gets the old settings' result, stored with the old version, and it is shown as "stale". One more inconsistency in the same code, by reading: a run cancelled during its last step still stores its result and `lastRun`, while its job says "cancelled".
- **Code excerpt** (`AdminAnalysisController.java:195-204`):
  ```java
    return JobsController.accepted(jobs.submit(user, spec, () -> {
      AnalysisResult r = analysis.run(user, a);
      results.save(id, new AnalysisResultStore.Stored(a.updatedAt(), user.username(), r));
      AnalysisDefinition.LastRun last = lastRun(user, r);
      store.update(s -> {
        s.analyses.replaceAll(x -> x.id().equals(id) ? x.withLastRun(last) : x);
        return null;
      });
      return r.withoutFindings();
    }));
  ```
- **Recommended fix:** in `delete`, cancel the user-visible runs of the target (`jobs.forTarget(...)` exists) before removing the result. In the run, store the result inside the `store.update` that sets `lastRun`, and only if the analysis is still there; otherwise discard it and end the job with "The analysis was deleted". At startup, remove stored results whose analysis no longer exists.
- **Effort / regression risk:** S / Low.
- **Regression test:** `AnalysisTest`: start a run that blocks in the scan, delete the analysis, let the run finish; expect no stored result for the id.
- **Evidence:** session 5 (25,010 entries, so a run takes about 7 s): created a saved quality analysis, started its run, deleted it while the job said `running 256` (204), waited: job `succeeded 25010`, `GET` of the analysis 404, and `data/analysis-results/an-….json` present with 10,447,900 bytes and 50,000 findings.
- **Lead verification:** Not re-run by the lead. Same leftover as P2-CLU-07, which reaches it from the shared-database side; fix both together.

#### P2-AUD-12: Minor observations (Informational)

- **Classification (lead):** severity **Informational**, confidence **High confidence**, effort S. Mixed.
- **Remediation:** **Fixed in part in Batch P2-H** (`0b7c0e0`): items 1, 2 and 5 are fixed. (1) The summary of an expired window of denials is built without the request that happened to write it: no request id, session or API client of the later request (`AccessDenials`, `AuditLog`; test `AccessDenialsTest.theSummaryOfEarlierDenialsDoesNotCarryTheRequestThatWroteIt`, fails before the batch). (2) A search of the file store stops at the synced head, so it shows no event whose write has not finished (`FileAuditStore`; `AuditGroupCommitTest.onlySyncedEventsAreSeen`, extended, fails before the batch). (5) The audit directory is synced after a new month's file is created and after a prune's renames and deletes. Item 3 (the cost of an append under the cluster lock) is an estimate without a measured need, left as it is. Item 4 was already fixed in Batch P2-D, where the page began to read `X-Audit-Limited`.
Each is by code reading unless a number is given; none is a demonstrated defect of consequence.

1. `AccessDenials.collapse` records the repeats of an expired window on the thread of the next request with the same key
   (`AccessDenials.java:198`). `AuditLog.Draft.build` (`AuditLog.java:433-434`) then stamps that later request's `requestId` and
   `session` (and API client) on an event about the earlier requests. The 10 s `flush()` path has no request and is correct.
2. `FileAuditStore.scanNewestFirst` reads the file as it is, including lines written but not yet synced; `readAfter` filters by
   the synced head (`// written, not synced yet`). A search can therefore show an event whose sync then fails and which is cut
   from the file. The Implementation log says events are "shown to readers … only once synced".
3. Each shared-store append is five statements under the cluster-wide advisory lock (`SET LOCAL lock_timeout`, the lock, the head
   read, the insert, the commit): 1.09 ms each on loopback (first 2,000, one thread). With a 0.5 ms network round trip that is
   roughly 300 audited actions a second for the whole cluster (estimate, not measured).
4. `web/src/api/hooks.ts` `downloadAuditExport` ignores `X-Audit-Limited` (web slice; mentioned with P2-AUD-03).
5. A new month's file is created without syncing the directory (`FileAuditStore.open`), and the prune's renames and deletes are
   not followed by a directory sync. On ext4 and XFS the journal keeps their order, so I do not expect loss there; POSIX does not promise it.
- **Lead verification:** Not run.

#### P2-CLU-09: Small notes (Informational)

- **Classification (lead):** severity **Informational**, confidence **Confirmed**, effort –. Notes.
- **Remediation:** **Fixed in part in Batch P2-H** (`0b7c0e0`): four of the notes are acted on: `SharedDocuments.createIfAbsent` takes the document's advisory lock (test `SharedDocumentsTest.aFirstImportWaitsForAFirstChangeOfTheSameDocument`, PostgreSQL, fails without it); `DurableFiles.forceDirectory` logs a directory sync that failed for a real reason and stays silent only where the file system does not support it; the vendored `FileLicenseStore` says in its header what was changed in this tree; and the README's `ENS_LICENSE_RECHECK` text says another instance sees an uploaded license within that time plus the store's own 5 s (the text was corrected; the interval is not passed into the vendored store). Left as they are, with their reasons: the 6-hour step after a delivery's last attempt (intended, and Batch P2-E's outbox expires deliveries by age); temporary files left by a crash (not cleaned up; they are named apart from the data files); leadership following the leader's connection (P2-CLU-04 now also checks the lock); no catch-up for cluster-locked cron jobs (entries in the warning window are announced again the next day).
- **Another instance sees an uploaded license after up to about 7 s, not 2 s.** `LicensingConfiguration` builds
  `new JdbcLicenseStore(shared, Licensing.PRODUCT)`, whose own recheck interval is 5 s
  (`JdbcLicenseStore.DEFAULT_RECHECK_INTERVAL`, used by `LicenseManager.refreshIfDue`), under the portal's 2 s snapshot.
  The README's `ENS_LICENSE_RECHECK` row says "within this time". Pass the configured interval to the store, or fix the text.
- **The vendored license files still say "Copied unchanged"** while `FileLicenseStore.replace` carries the LIC-04 fsync
  change made in this tree. Whoever next updates the library from upstream will lose it unless the header says so.
- **After a delivery's last attempt, the webhook's other deliveries are postponed by the 6 h step again**
  (`recordFailure` returns `retryAt(at, d.attempts(), …)` also on the give-up path and `attempt` passes it to `postpone`).
  It reads as intended ("wait as long as the one just tried"), but it is why a dead receiver's backlog loses only one
  delivery per 17 to 20 hours (P2-CLU-01, P2-CLU-02).
- **`SharedDocuments.createIfAbsent(name, content)`** (two arguments) takes no advisory lock, while `update` inserts a
  missing document with a plain `INSERT`. A first-ever import on one replica racing a first change on another can make
  the `update` fail once with a duplicate key. Self-healing on retry; one-time.
- **`DurableFiles.forceDirectory` ignores every `IOException`**, so a real fsync error on the directory (not only "not
  supported here") reports success. Temporary files of `UNIQUE_TEMP` writes left by a crash are never cleaned up.
- **Leadership follows the leader's own connection, not its ability to work.** A leader whose pool is exhausted keeps the
  lock while its forwarders cannot read events; no other replica takes over.
- **Cluster-locked cron jobs have no catch-up.** All replicas fire at the same instant; if the lock cannot be taken then
  (a database blip at 06:07 UTC), `entry-expiry` is skipped until the next day.
- **Lead verification:** Code analysis by the reviewer.

#### P2-ENT-12: A certificate the directory returns as `userCertificate;binary` is not found under a field named `userCertificate`

- **Classification (lead):** severity **Informational**, confidence **Confirmed on the in-memory directory**, effort S. First-pass gap.
- **Status:** first-pass gap (code older than 5792c26; ENT-01 made the bytes round-trip, the name was not part of it, and REMEDIATION_PLAN lists OpenLDAP's `userCertificate;binary` among the things not tested).
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): a field's attribute is found under the name the directory uses, with or without `;binary`, and written back under that same name (`EntryService`). Test: `EntryChangesTest.aCertificateIsFoundAndWrittenUnderTheNameTheDirectoryUses` (fails with the lookup switched off). The entry list and the other read paths are not changed: they show what the directory names. **Not verified on OpenLDAP**, which is the directory that names certificates this way.
- **Category / Severity / Confidence:** Functional / Informational / Confirmed on the in-memory server for the naming (`p9`); that OpenLDAP answers a request for `userCertificate` with `userCertificate;binary` is from RFC 4522 and experience, not verified here.
- **Location:** `backend/src/main/java/com/winllc/dsp/ldap/LdapDirectory.java:1070-1071` (`toEntry`); `model/DirectoryEntry.java:22` (`values`).
- **What happens:** `toEntry` keys values by the name the server sent, option included; `values("userCertificate")` looks up exactly `usercertificate`. A form field named `userCertificate` therefore shows nothing on a directory that answers with `;binary`, and a save sends the attribute without the option, which such a directory refuses. A field named `userCertificate;binary` works (`Patterns.ATTRIBUTE` allows options and `isBinary` ignores them), but then it does not work on Active Directory, which uses the plain name; nothing in the form editor or the linter says which one a directory needs. `X509AuthService` asks for both names for this reason.
- **Root cause:** Attribute options are part of the key on reading and not on looking up.
- **Impact and growth:** An empty certificate field, or a refused save, until the administrator finds the other spelling.
- **Code excerpt:**
  ```java
      String name = a.getName().toLowerCase(Locale.ROOT);
      List<String> values = attributes.computeIfAbsent(name, k -> new ArrayList<>());
  ```
- **Recommended fix:** In `DirectoryEntry.values`, fall back to the key with `;binary` (and to the base name when asked with it); write a binary attribute under the name the entry was read with. Or have the form linter warn when the schema's syntax needs the `;binary` spelling.
- **Effort / Regression risk:** S / Low.
- **Regression test or measurement:** An entry stored with `userCertificate;binary` shows its certificate in a form whose field is `userCertificate`, and saving a new one succeeds.
- **Evidence:** `p9/BinaryProbe.java`: `asked for userCertificate: keys = [usercertificate;binary], values("userCertificate") = 0, values("userCertificate;binary") = 1`.
- **Lead verification:** Not re-run by the lead; needs OpenLDAP to confirm in practice.

#### P2-ENT-13: A sorted window refused with operationsError, protocolError or other fails the list instead of falling back to the portal's sort

- **Classification (lead):** severity **Informational**, confidence **Potential**, effort S. New (Batch G).
- **Status:** new (Batch G).
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): a sorted page refused twice (the second time on a new connection) with result 1, 2 or 80 is treated like a refused sort: the portal sorts that search itself for a minute instead of failing every page view (`LdapDirectory`). Test: `SortedPageTest.aRefusalThatSaysNothingOfWhyLeavesTheSortToThePortal` (fails before the batch). A directory that is really failing fails the plain search too, so the error is not hidden. **Which directories answer a sort they cannot serve this way was not checked on a real server.**
- **Category / Severity / Confidence:** Reliability / Informational / Potential (code analysis; no directory known to answer this way was available).
- **Location:** `backend/src/main/java/com/winllc/dsp/ldap/LdapDirectory.java:900` and `931-935` (`sortedPage`, `refusedView`).
- **What happens:** A refusal falls back to the portal's sort only for result codes that leave the connection usable. Codes 1, 2 and 80 do not, so the page is tried once more on a new connection and then fails (502 for codes 1 and 2, 503 for 80); nothing is remembered, so every later page view does the same, giving up the pooled connection of each attempt (`keep = ResultCode.isConnectionUsable(rc)`). `LIST_SERVER_SORT=false` is the only way out and applies to all directories.
- **Code excerpt:**
  ```java
          if (!refusedView(rc)) throw wrap(e);
  ```
- **Recommended fix:** When the second attempt fails with one of these three codes, remember a refusal for a minute and let the caller sort; a directory that is really down fails the plain scan anyway.
- **Effort / Regression risk:** S / Low.
- **Regression test or measurement:** In `EntryListSortTest`, with an interceptor answering the sorted search with result code 80: the list is served by the portal's sort.
- **Evidence:** Code reading only.
- **Lead verification:** Not run.

#### P2-ENT-14: The batched DN look-up reports as missing an entry that a single read finds, when the DN names its RDN attribute by OID

- **Classification (lead):** severity **Informational**, confidence **Confirmed (reviewer's probe)**, effort S. Regression (Batch D).
- **Status:** regression of ENT-03 (Batch D, `dd2dec5`).
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): when a batched look-up's answer holds an entry that none of the asked DNs claimed, the DNs still unmatched are read one by one, as before the batching, instead of being reported missing: a DN that names its attribute by OID or by an alias is found (`LdapDirectory.findByDns`). Test: `FindByDnTest.aDnThatNamesItsAttributeByOidIsFoundAsASingleReadFindsIt` (fails before the batch). The cost is one read for each such DN, only when the batch could not match.
- **Category / Severity / Confidence:** Functional / Informational / Confirmed by probe on the in-memory server (`p12`).
- **Location:** `backend/src/main/java/com/winllc/dsp/ldap/LdapDirectory.java:569` (`findByDn`; the clearing at 606).
- **What happens:** `findByDn` searches under the parent for the RDNs and keeps the entries whose normalized DN equals a requested one; when the search was not cut short, every DN still unmatched is taken to be missing. A DN whose RDN is written `2.5.4.3=Ann Lee` matches the entry `cn=Ann Lee` on the server, but the two normalize to different strings in the portal, so the entry is found and then discarded. Before Batch D each DN was read on its own, which finds it. The callers are the look-ups of DN-valued drop-down values (labels, and whether a submitted value is an option) and of group members. Values written this way are rare: directories and the portal's own drop-downs produce the usual names.
- **Root cause:** DNs are compared by their text form, without the schema's attribute names.
- **Impact and growth:** A valid value is shown without its label or refused as "not an option". Does not grow.
- **Code excerpt:**
  ```java
              String key = normalDn(e.dn());
              if (key != null && left.remove(key)) out.put(key, e);
            }
            if (!r.truncated()) left.clear();
  ```
- **Recommended fix:** Before clearing, read on their own the unmatched DNs when the search returned more entries than were matched (an entry came back that no requested DN claimed), or key both sides with the schema's primary attribute names.
- **Effort / Regression risk:** S / Low.
- **Regression test or measurement:** `findByDn(List.of("2.5.4.3=Ann Lee,dc=example,dc=com"), null, ...)` returns the entry, with one extra read only in that case.
- **Evidence:** `p12/AliasProbe.java`:
  ```
  cn=Ann Lee,dc=example,dc=com  ->  read alone: found, findByDn: found
  CN=ann  lee, DC=example,DC=com  ->  read alone: found, findByDn: found
  commonName=Ann Lee,dc=example,dc=com  ->  read alone: missing, findByDn: missing
  2.5.4.3=Ann Lee,dc=example,dc=com  ->  read alone: found, findByDn: missing
  ```
  (The in-memory server does not resolve the `commonName` spelling in a DN at all; a server that does would show the same difference for it. Not verified on one.)
- **Lead verification:** Not re-run by the lead.

#### P2-FEC-15: Validation parity, remaining differences found by the differential run (none blocks valid input in practice)

- **Classification (lead):** severity **Informational**, confidence **Confirmed**, effort –. Residue of FE-04 and FE-12.
- **Status:** residue of FE-04 and FE-12
- **Remediation:** **Fixed in part in Batch P2-I** (`f039d9e`): the browser now refuses a generalized time with an offset of `+00` or `-00` (as the server does) and takes 29 February of the year 0000 written as `0000-02-29` or `00000229` (it counted the days of a month with `Date.UTC`, which reads the years 0 to 99 as 1900 to 1999). The shared fixture has these values for both sides, and the finding's lookbehind pattern among the patterns neither side runs (it was refused already: by the server since Batch P2-A, by the browser since Batch P2-B). Left as they are, the browser being the stricter side in both: a generalized time on 29 February of the year 100, and a `+` in an attribute type of a DN. **Correction to the text above:** the server does not take 29 February of the year 0000 "in every form": `Dates.parse` returns it for `0000-02-29` and `00000229` and returns nothing for a generalized time (`00000229000000Z`, also with minutes or hours only, or with `+0000`); and it reads `01000229000000Z` as 27 February 0100, not as the 29th. Checked by calling `Dates.parse` directly.
- **Category / Severity / Confidence:** Browser and server disagree on rare input / Informational / Confirmed by probe.
- **Location:** `shared/src/validation.ts` (`isDateValue`, `translate`), `shared/src/dn.ts` (`parseDn`); server `Dates.parse`, `Dns.isValid`.
- **What was found:**
  - **Dates.** The browser accepts a generalized time with an hours-only zero offset (`2026123023+00`, `20261231230000+00`); the server refuses it, although the syntax pattern in `Dates.parse` admits it, so the refusal comes from UnboundID's `decodeGeneralizedTime` (its source was not read; `-00` was not tried). `-05`, `+0530` and `Z` agree. The server accepts 29 February of year 0000 in every form (`0000-02-29`, `00000229`), and of year 0100 as a generalized time; the browser refuses them. In the browser `Date.UTC` reads years 0 to 99 as 1900 to 1999.
  - **Patterns.** Look-behinds containing unbounded repetition give different verdicts (`(?<=\$*\!*)[^\]]` on `%`: browser yes, server no). Which side is right was not established; the server's verdict is the one that counts. Treat a quantifier other than `?` or `{n}` inside a look-behind as not portable.
  - **DNs.** The server accepts strings with `+` inside an attribute type, such as `+=` or `a+cn=x`; the browser refuses them. No case was found where the browser accepts a DN the server refuses (0 in 198,000 DN cases).
- **Recommended fix:** In `isDateValue` refuse `[+-]00` without minutes; add the look-behind rule above to `translate`; leave the DN difference (the browser is the stricter and the more correct side). Add one fixture line for each.
- **Effort / Regression risk:** S / Low.
- **Evidence:** `out/r1.*`, `out/r11.*`, `out/r23.*`, `cmp.mjs`, `cmp2.mjs`, `cmp3.mjs`. Over the three runs: dates, 120 browser-only (all ending `+00`) and 77 server-only (29 February of year 0000 in any form: 74; of year 0100 as a generalized time: 3); DNs, 1,395 server-only of 198,000, all with a plain or escaped `+` in an attribute-type position, and 0 browser-only.
- **Lead verification:** Reviewer's differential run of 1.5 million cases.

#### P2-FEC-16: Smaller observations (each concrete, none urgent)

- **Classification (lead):** severity **Informational**, confidence **Confirmed**, effort –. New.
- **Status / Severity:** new / Informational. Confidence: code analysis.
- **Remediation:** **Fixed in Batch P2-I** (`a4343dd`): all eight observations. The list of jobs is asked for again alone (`exact: true`; on cancel also the cancelled job). A run of an analysis found in progress is followed to its end like one started on the page. The directory browser says when a container has more children than the server lists. The `mailto:` link of an e-mail value is encoded (`@` kept). The directory search drop-down clears its close-on-blur timer when the focus comes back. A chart read from the explorer's address is taken only when its settings have the right types. A file handed to the browser is kept for 40 s, not 1 s. A page's error message is also cleared when only the query string changes. Tests in `api/__tests__/exports.test.ts`, `api/__tests__/polling.test.tsx`, `components/__tests__/dn-browser.test.tsx`, `form-races.test.tsx`, `lazy-pages.test.tsx`, `metrics.test.tsx`.
- `invalidateQueries({ queryKey: ['jobs'] })` (`hooks.ts:635`, `:698`, `:883`) is a prefix match: every cancel, seen and dismiss also refetches each mounted `['jobs', id]` and `['jobs', id, 'result']`. The result is small (analysis results come without findings), so this costs a few redundant requests per job event. Use `exact: true`.
- `useAnalysisRun` follows a joined run through the jobs list. If the list poll (1.5 s) sees the job finished before the job poll (1 s) does, `trackedId` becomes undefined, the watch is released in the same commit, and `JobsMenu` announces a run the user is looking at. The result is still refreshed, because `JobsMenu` invalidates the analysis queries itself.
- `DnBrowser` ignores `BrowseResult.truncated` (the server stops at 500 children): a container with more children shows 500 of them with no note.
- `EntryDetails.tsx:29`: `mailto:${v}` is built from directory data without encoding, so a stored value such as `a@b.c?cc=…&body=…` produces a link that pre-fills other headers. Use `mailto:${encodeURIComponent(v)}`.
- `DirectorySearchSelect.tsx:142`: the blur timer is not cleared on refocus (the sibling `MultiSelect` clears its own), so removing a chip and continuing to type within 150 ms closes the list under the cursor.
- `decodeWidget` checks only `definitionId` and `kind`. A hand-edited `?w=` link with, say, a numeric `filter` throws in `normalizeWidget` and shows the page error screen.
- `csv.ts`: the formula guard and quoting are correct for the metric tables it is used for. `saveBlob` revokes the object URL after 1 s; FileSaver-style code waits about 40 s because some browsers start large downloads late. Server exports are still buffered with `blob()`, which the first pass recorded under FE-08.
- `PageFrame` resets its boundary on a path change only, so after a page error a navigation that changes only the query string (Back within the explorer) keeps the error screen until Reload.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEP-18: smaller page-level observations

- **Classification (lead):** severity **Informational**, confidence **Confirmed**, effort –. First-pass gap.
Each confirmed by reading the code; none has a demonstrated serious consequence.
- **Remediation:** **Fixed in Batch P2-I** (`84553d8`): all eight observations, the last in part. My profile says "Single sign-on" for OpenID Connect and SAML, and offers "Open" only with the license for the directory pages. "Export custom" asks for the file like the other downloads (it is a button now), so a refusal is shown and not saved as the file. The pages of one entry, group, dashboard or directory overview start anew when the address names another one. The search on "Find groups" is kept in the address (`?q=`); cancelling the question for several requests keeps them ticked. `?edit=1` on an entry one may only read is the whole read view. Saving an analysis asks for its latest result again. The permissions page shows the first definition when the address names one that is gone. The schema's editing and import dialogs stay open while their save is on its way; they still close on Escape while one types and nothing is being saved. Tests in `api/__tests__/analysis-save.test.tsx`, `components/__tests__/entries.test.tsx`, `groups.test.tsx`, `license.test.tsx`, `permissions.test.tsx`, `schema-filter.test.tsx`. In a browser: the group search was still there after Back from a group.
- `pages/MyProfilePage.tsx:116`: `user.authMethod === 'x509' ? … : 'Password'` — the shared type is `'password' | 'x509' | 'oidc' | 'saml'`, so a single-sign-on user reads "Signed in with Password". The "Open" link to `/d/<slug>/entry` is shown whenever `definition.access !== 'none'`, also without the `directory-editor` feature (it then leads to "not licensed").
- `pages/admin/SchemaPage.tsx:397`: "Export custom" is a plain `<a href="/api/admin/schema/export" download>`; with an expired session or without `schema-transfer` the browser saves or shows the JSON error instead of the app handling it (the other downloads go through `fetch` and `responseError`). Browser behaviour not verified. Lead steps: let the session expire (or delete the cookie), click Export custom.
- State not keyed by entity on same-route history jumps (same mechanism as P2-FEP-01, harmless here): `EntryPage` (`confirmDelete`, `showRaw`), `GroupPage` sub-state (member page and filter), `DashboardPage`, `OverviewPage` (`refreshError`). `EntryForm` itself is keyed by DN (`key={e.dn}`), so no entry is saved over another.
- `pages/GroupsPage.tsx`: the "find" tab's search text is component state, not in the URL (Back from a group returns to an empty search); `RequestQueue` clears the whole selection when the bulk dialog is *cancelled* (`onClose` does `setSelected(new Set())` for Cancel and Done alike).
- `pages/EntryPage.tsx`: `?edit=1` on an entry the user can only read hides the header actions (`!editing && …`) and shows the read view; removing the parameter by hand is the only way to get History back (administrators).
- `pages/admin/AnalysisEditorPage.tsx`: after Save, `update.onSuccess` refreshes `keys.analysis(id)` but not the latest result, so the "results are from an older version" notice (`latest.data?.stale`) appears only after a reload.
- `pages/admin/PermissionsPage.tsx`: `?definition=<id of a deleted definition>` leaves the right pane blank instead of selecting the first definition.
- `pages/admin/SchemaPage.tsx`: the attribute and object-class editor modals close on Escape or a backdrop click, also while typing and while a save is pending; the request still completes, but its outcome is shown only inside the modal (`<ErrorAlert error={saveAttribute.error} />`, and the success toast is a `mutate`-level callback), so after such a close neither the error nor the success is reported.
- **Lead verification:** Code analysis by the reviewer.

#### P2-GRP-17: Notification mail: only ending entries are announced; there is no notice before a group membership ends

- **Classification (lead):** severity **Informational**, confidence **Confirmed**, effort –. First-pass gap.
- **Status:** first-pass gap. **Severity:** Informational. **Confidence:** Confirmed by code analysis.
- **Remediation:** **Left as it is (decided in Batch P2-H, 2026-12-23):** mail before a group membership ends, and to owners for a new request, would be new features, not corrections, and are left to the owner to decide. The reliability notes are unchanged: one failed mail does not stop the others, a missed 06:07 run costs at most the last day's notice, and SMTP being down costs up to 10 s an entry on a scheduler thread.
- **Location:** `expiry/EntryExpiryService.java:101-103` (the daily run), `service/Mailer.java`; no mail is sent anywhere under `groups/`.
- **What I found:**
  - `Mailer` is used only by the entry-expiry run (sponsors of entries that end). Members and owners get no mail before a time-limited group membership ends, and owners get none for a new request.
  - One failed mail does not stop the others: `Mailer.send` catches `MailException`, and each notice has its own try/catch.
  - Several replicas: the 06:07 UTC cron fires on each, and `runLocked("entry-expiry", 30 min, 1 min)` lets one run. A second run, with duplicate mail, webhook and audit events, needs a replica whose clock is behind by more than the time the lock is held (the run's duration, at least one minute).
  - There is no catch-up: if no replica is up at 06:07, that day's notices are not sent. Entries inside the warning window are announced again the next day, so only the last day can be missed. Announcing every day in the window is the documented design.
  - With SMTP unreachable, each due entry waits up to the 10 s connect timeout on a scheduler thread (250 entries: about 42 minutes).
- **Lead verification:** Code analysis by the reviewer.

#### P2-INF-20: Informational notes

- **Classification (lead):** severity **Informational**, confidence **Confirmed**, effort S each. Notes.
- **Remediation:** **Batch P2-J** (`508773f`), note by note, in the order below. **Resolved (9):** the `.trivyignore` comment now says that the web image's build updates its packages too (the exceptions themselves are unchanged). The web image's Dockerfile empties the base image's document directory before the client is copied in (not built here: no container engine). `env.template` carries the three sign-in limits. `PORT`, `LOGIN_HINT` and `DEMO_DIRECTORIES` are in the README. The chart README no longer says "there is no database" and "one replica" beside the section on several replicas (the main README's Releases paragraph had been corrected in Batch P2-G). The installer says in the same line that `generate-dev-certs.sh` makes throw-away keys with a published password, for a test only. A CI run for `main` or a tag is no longer cancelled by a later one (`cancel-in-progress` only for pull requests). The chart's NOTES warn when an ingress or route is on and `web.trustedProxies` is empty. The documented PostgreSQL minimum is 15 (13 left upstream support in November 2025 and 14 in November 2026). **Resolved in the main point (2):** an upload over `MAX_BODY_SIZE` to `/api` is answered by the web tier with 413 in the API's JSON error format (`code: too_large`), in both templates, checked by the new `scripts/test-nginx-refusals.sh` against a real nginx; the web tier's 429 still has no `Retry-After`, accepted: the limiter does not say when it will admit the next request, the portal's client does not read the header, and a fixed number would be a guess. The chart validation step now fails when a values file does not render (`set -o pipefail` in that step); a workflow-wide `defaults: run: shell: bash` was not set, because it changes how every step of a pipeline fails that cannot be run from here. **Answered in the documentation (3):** HTTPS without certificate sign-in (`X509_ENABLED=false` after installing; the installer's flag still sets both, since changing its meaning would change existing install scripts). The settings the chart has no value for are listed with `api.extraEnv` in the chart README. The `ulimit -n` line under `/bin/sh` has a shellcheck directive that says why it stays (the image's `sh` has it); the `ENGINE_QUIET` warning is a false positive, as the note says. **Accepted, unchanged (4):** no upstream keep-alive (harmless at this scale, as the note says, and it needs the dynamic resolution reworked). `packages: write` on pull-request runs of the `image` job (removing it means a publish job of its own: a change to the release pipeline, which cannot be rehearsed here, see R2-4.1). Versions pinned inside scripts are not seen by Dependabot (it reads manifests only; they stay on the hand-kept list). The systemd unit's restart without a start limit (no systemd here to try one on, and a unit that gives up after a few tries would also stay down after a database that was briefly away at boot).
- **Status:** new or first-pass gap, as each note says. **Category / Severity / Confidence:**
  Documentation, hygiene / Informational / Confirmed by reading unless a note says otherwise.
- Each note names its own location and fix; none needs a regression test beyond the change itself, and
  each is an S effort with no regression risk unless stated.

- **`.trivyignore` comment is wrong about the web image.** The comment written at the 2026-12-13 review
  says "the web image has no update step: its base digest decides", but `web/Dockerfile` has
  `RUN yum -y update && yum clean all ...`. The exceptions themselves are dated (review by 2027-01-15).
- **The web image still serves the base image's sample files.** `web/Dockerfile` copies the client over
  `/usr/share/nginx/html`; `scripts/package.sh` has to exclude `icons`, `404.html`, `50x.html`,
  `nginx-logo.png`, `poweredby.png`, `system_noindex_logo.png` when it extracts the client ("The client
  was copied over the nginx base image's sample pages"). They are reachable at `/poweredby.png` and so on
  and disclose the server product. Empty the directory in the Dockerfile before the copy.
- **`env.template` is not "every setting".** The package README calls it that and names
  `WEB_SIGN_IN_LIMIT_PER_MINUTE` and `LOGIN_RATE_LIMIT_PER_MINUTE`; neither is in the template (both work
  when added, through `env_file` and the web service's environment).
- **Undocumented settings in the README:** `DEMO_DIRECTORIES`, `LOGIN_HINT`, `PORT` (read by
  `application.yml`). No documented name is missing from the code, and no documented default differs.
- **Stale chart README sentences:** "Both are PVCs. There is no database." and the table's "one replica,
  `Recreate`" stand next to the HA section; the main README's Releases paragraph says the `image` job
  pushes the chart (the `release` job does).
- **nginx answers its own errors on `/api` in HTML** except the sign-in 429: an upload one byte over
  `MAX_BODY_SIZE` gets nginx's HTML 413, so the API's JSON message about `IMPORT_MAX_BYTES` is never seen
  when both are at the default 5 MB; a schema import sent as JSON reaches the limit below 5 MB of text.
  The nginx 429 has no `Retry-After` (the API's has).
- **No upstream keep-alive:** nginx opens a connection to the API per request (`Connection: close` seen
  by the upstream in probe 10). Harmless at this scale; an `upstream` block with `keepalive` would need
  the dynamic-resolution setup reworked.
- **`install.sh --https` always sets `X509_ENABLED=true`**, so HTTPS and certificate sign-in cannot be
  chosen separately at install time (the operator can edit `.env` afterwards).
- **`scripts/generate-dev-certs.sh` ships in the customer package** and `install.sh` suggests it "for a
  test setup": unencrypted CA key, a fixed, well-known `.p12` password, `chmod 0644 server.key proxy-secret`. Its
  output is fit for a test only; the hint should say so in the same line.
- **CI concurrency cancels release runs:** `concurrency: ci-${{ github.ref }}` with
  `cancel-in-progress: true` also applies to tag refs and to `main`. Re-pushing a tag, or a second merge
  to `main`, cancels a run that may be between "push API image" and "push web image", or between signing
  and upload. Use `cancel-in-progress: ${{ github.event_name == 'pull_request' }}`.
- **The `image` job holds `packages: write` on pull-request runs** of same-repository branches (the
  publish step is skipped, forks get a read-only token). Splitting publish into its own job would remove it.
- **Default `run` shell without `pipefail`:** steps without `shell: bash` run `bash -e`; a failing
  `helm template` in `helm template ... | kubeconform` would go unnoticed (mitigated today by the
  preceding `helm lint --strict`). `defaults: run: shell: bash` at workflow level fixes all of them.
- **Dependabot does not see the versions pinned inside scripts:** Trivy 0.75.0, kubeconform, the
  podman-compose versions and the Maven wrapper are updated by hand only.
- **Chart NOTES do not warn** when `ingress.enabled` or `route.enabled` is set and `web.trustedProxies`
  is empty, the case in which every user shares the ingress controller's address (documented in the
  README and recorded in the first pass as accepted).
- **The chart has no values for** mail (`SMTP_*`/`MAIL_FROM`), `API_FAILED_TOKEN_LIMIT_PER_MINUTE`,
  `SSO_START_LIMIT_PER_MINUTE`, the jobs and webhook timeouts; `api.extraEnv` is the only way.
- **Documented database minimum:** the README and chart README say "PostgreSQL (13 or later)". By the
  upstream schedule as I know it (not checked offline) 13 left support in November 2025 and 14 in
  November 2026; the documented floor should move to a supported major.
- **systemd:** `Restart=on-failure` with `RestartSec=5` and the default start limit never stops retrying
  an API that refuses to start (a configuration error), one failed start every few seconds in the
  journal. `StartLimitIntervalSec=`/`StartLimitBurst=` sized to the start-up time would make it give up
  visibly. The hardening set is otherwise thorough.
- **shellcheck:** the only warning that stands is `ulimit -n` under `#!/bin/sh` in
  `deploy/openldap/entrypoint.sh` (the image's `sh` decides whether it works). The "unused"
  `ENGINE_QUIET` in `portal.sh` is a false positive: the sourced `engine.sh` reads it.
- **Lead verification:** Read by the reviewer; not re-checked item by item.

#### P2-JOB-10: "Seen" set through another replica never reaches the replica that owns the job

- **Classification (lead):** severity **Informational**, confidence **High confidence**, effort S. New (Batches F and J).
- **Status:** new (the per-replica read of the job list came with the JOB-01 and JOB-04 changes).
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): the job's own replica takes "seen" from the shared job row when another replica set it there: seen in either copy is seen (`JobService`, `Job`). Test: `SharedStoreTest.jobsShowAndCancelFromAnotherReplica`, extended (PostgreSQL; fails before the batch).
- **Category / Severity / Confidence:** functional, multi-replica only / **Informational** / **High confidence**: code reading, not run (needs two replicas).
- **Location:** `jobs/JobService.java:609-628` (`markSeen`) and `:530-538` (`shared`); `jobs/JobMirror.java:128-133` (`markSeen`).
- **What happens:** replica B marks a job of replica A as seen by rewriting `view_json` in the table. Replica A answers the job list with its in-memory copy whenever it has one (`Job.View v = (local != null ? local : j).view();`), and that copy still says unseen. With requests alternating between replicas, the finished job shows as "new" again on every poll that A answers, until a "seen" request happens to reach A.
- **Root cause:** for its own jobs a replica trusts memory over the table, and nothing carries the flag back (cancellation has `cancel_requested` for this; "seen" has no equivalent).
- **Impact:** the bell badge and the "new" highlight flicker; it corrects itself. `JobMirror.markSeen` is also a read-then-write of the whole view without a condition, so it can write back an older view if it overlaps a publish; the UI only marks finished jobs, which makes that unlikely.
- **Code excerpt** (`JobService.java:533-535`):
  ```java
      for (Job j : mirror.backgroundOf(user.key())) {
        Job local = jobs.get(j.id);
        Job.View v = (local != null ? local : j).view();
  ```
- **Recommended fix:** in `shared()`, show a job as seen when either copy says so, and apply it to the local job (`local.markSeen()`), or keep `seen` in a column of its own that `markSeen` sets with one `UPDATE`.
- **Effort / regression risk:** S / Low.
- **Regression test:** two `JobService` instances on one database (as the cluster tests do): mark seen on the second, list on the first, expect `seen: true`.
- **Evidence:** reading only.
- **Lead verification:** Not run (needs two replicas).

#### P2-JOB-11: A findings page number large enough to overflow returns the first page

- **Classification (lead):** severity **Informational**, confidence **Confirmed (reviewer's run)**, effort S. First-pass gap.
- **Status:** first-pass gap.
- **Remediation:** **Fixed in Batch P2-H** (`0b7c0e0`): the offset of a findings page is computed in 64 bits; a page number past the end returns no items (`AnalysisFindings`). Test: `AnalysisTest`, page 2147483647 (before the batch: the first page).
- **Category / Severity / Confidence:** input validation / **Informational** / **Confirmed**, end to end.
- **Location:** `analysis/AnalysisFindings.java:70-79` (`page`), `web/AdminAnalysisController.java:249` (only `page < 1` is refused).
- **What happens:** `(page - 1) * pageSize` is computed in `int`. For `page=2147483647&pageSize=200` it is negative, the test `total >= from` is always true, and the first page comes back labelled as page 2147483647. No error, administrators only.
- **Code excerpt:**
  ```java
    int from = (query.page() - 1) * query.pageSize();
  ```
- **Recommended fix:** compute in `long`, or refuse `page > 1_000_000`.
- **Effort / regression risk:** S / Low.
- **Regression test:** `page=2147483647&pageSize=200` returns no items.
- **Evidence:** session 2: `…/findings?page=2147483647&pageSize=200` → 200 with the first finding; `page=99999&pageSize=200` → 200 with no items.
- **Lead verification:** Not re-run by the lead.
