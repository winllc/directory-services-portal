# Frontend Plugin and Library Audit

Audit date: 2026-12-12, revision `5792c26`. Scope: `web/` (React SPA), `shared/src` (shared TypeScript helpers), the nginx templates and the Vite build.

**Remediation status:** the findings below describe the audited revision. Batch A fixed FE-01. Batch D fixed FE-02, FE-03, FE-05, FE-06 and FE-13, and FE-08's session and license handling (downloads are still buffered with `blob()`). Batch M fixed FE-04 and FE-12: field patterns are translated to JavaScript or left to the server's check, DNs are parsed as the server parses them, and the DN browser's *Up* compares DNs. `@dsp/shared` now has tests (the parity fixture, `dn.test.ts`). Batch N fixed FE-07 and FE-18: the administration and metrics pages are fetched when first opened, React and the router are a vendor chunk kept across releases, a tab whose page file is gone after a release reloads once, and nginx compresses at level 5 and sends `immutable` for hashed files. FE-18's `text/javascript` gap was not live with upstream nginx's MIME table (section 3). Batch R fixed FE-09, FE-10, FE-11, FE-14, FE-15 and FE-17: search boxes follow the URL, a created form or definition opens at once, errors and a page past the end are shown as such, failed copies are reported, the schema filter filters a step behind the typed text (B-13), and ad-hoc chart results no longer depend on the charts' order or display fields. The duplicate first-load requests (row "Duplicate requests" below) were not reproduced: the production build asks for each endpoint once. Each fix has regression tests except FE-13 and FE-18 (a CI check instead); see the Implementation log in [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md).

**Second pass (2026-12-22):** the audit was run again on revision `2d1cf59` (release `v0.0.15`), after all the batches below were merged. Its results are in the "Second pass" section of this document; several first-pass fixes were found incomplete (see REMEDIATION_PLAN.md, "First-pass items re-opened by the second pass").

## 1. Summary

**The application uses none of the plugin families the audit brief lists.**
- No jQuery, DataTables, Bootstrap, Select2, chart library, date or time picker, rich-text editor, upload library, validation library, notification library or tooltip library is present in `package.json`, `package-lock.json` or the source.
- Charts are hand-written SVG components (`web/src/components/charts/*`).
- Modals, toasts, the select-search widget and the DN browser are in-house React components.

The plugin-lifecycle questions in the brief therefore apply to those in-house components and to the React and react-query lifecycle. They were tested as follows.

| Check | Result |
|---|---|
| Repeated SPA navigation (150 navigations across all main pages, Playwright Chromium) | JS heap 7.6 → 7.7 → 7.3 MB after GC; no growth; no console errors |
| Timers, listeners, `ResizeObserver` cleanup | All effects return cleanups (reviewed); no leak found |
| Modal open, type, close cycles | **Defect FE-01**: focus jumps on every re-render (Confirmed). The modal's listener is removed correctly |
| Duplicate requests | First load after sign-in fetches `/api/info` and `/api/license` twice each; `/api/jobs` is polled in hidden tabs (FE-02 / polling). **Correction (Batch R):** not reproduced with the production build, of this revision or the audited one: each endpoint is asked for once after sign-in, and `/api/info` once more before it, anonymously, by design. The count was probably taken on the development server, where `StrictMode` mounts components twice (not verified) |
| Repeated form submission | EntryForm disables submit while saving (OK). ImportDialog (FE-03) and the Withdraw button (FE-13) allow double submission |
| Session expiry | A 401 `session_expired` clears the user and the query cache once, with no loop (OK). Raw-fetch downloads bypass this (FE-08) |
| Long-open tab | Polling continues forever for 404'd jobs (FE-02); otherwise bounded |

## 2. Library inventory (resolved from `package-lock.json` v3)

### Runtime (shipped to browsers)

| Package | Version | Declared range | Where initialized or used | Purpose | Notes |
|---|---|---|---|---|---|
| react | 19.3.1 | ^19 | everywhere | UI | — |
| react-dom | 19.3.1 | ^19 | `web/src/main.tsx` (`createRoot`) | Rendering | Blocks `javascript:` hrefs |
| react-router-dom → react-router | 7.18.4 | ^7.1.0 | `web/src/main.tsx` (`BrowserRouter`), `web/src/App.tsx` (routes) | Client routing | npm audit: 2 high advisories, not reachable (BUILD-01). Pulls `cookie` 1.1.1 and `set-cookie-parser` 2.7.2 (server helpers, unused, tree-shaken) |
| @tanstack/react-query (+ query-core) | 5.104.2 | ^5 | `web/src/main.tsx` (`QueryClient`: staleTime 15 s, `refetchOnWindowFocus: false`, no retry on 4xx), `web/src/api/hooks.ts` | Server state, polling | Single copy |
| lucide-react | 1.57.0 | ^1 | named imports in components (92 icons) | Icons | Tree-shaken |
| scheduler | 0.28.0 | (via react-dom) | — | — | — |
| @dsp/shared | workspace | — | `shared/src` (`dn.ts`, `validation.ts`, `schema.ts`, `types.ts`) | DN parsing, client validation, form lint | **No tests** (FE-12); since Batch M, the parity fixture and `dn.test.ts` |

### Development and test only

| Package | Version | Notes |
|---|---|---|
| vite | 8.3.4 (rolldown 1.2.14) | Build; no chunking config |
| @vitejs/plugin-react | 6.1.2 | In `web/node_modules` (not hoisted) |
| vitest | 5.0.5 | 18 files / 111 tests pass |
| jsdom | 25.0.1 | Brings ws 8.22.0 (advisory, dev only) |
| @testing-library/react, /dom, /jest-dom, /user-event | 16.3.3, 10.4.2, 6.9.1, 14.6.8 | |
| @playwright/test, playwright, playwright-core | 1.56.1 | a11y e2e |
| @axe-core/playwright, axe-core | 4.13.0 | |
| typescript (root) | 7.0.2 | Typecheck passes |
| @types/react, @types/react-dom | 19.3.0 | |
| concurrently | 9.2.5 | Dev scripts |

**Duplicates:**
- No runtime package is loaded twice, and no two runtime libraries overlap in function.
- Dev-only duplicates (no runtime effect): `dom-accessibility-api`, `ansi-styles`, `supports-color`, `rrweb-cssom`, `fsevents`.

**Unused runtime dependencies:** none.

## 3. Bundle and loading (measured)

`npx vite build` (Vite 8.3.4, 2046 modules):

| Asset | Raw | gzip |
|---|---|---|
| `index.html` | 0.47 kB | 0.30 kB |
| `assets/index-*.css` | 48.99 kB | 10.41 kB |
| `assets/index-*.js` (single chunk) | **665.23 kB** | **188.16 kB** |

Module share before minification (relative only): react-dom ~537 kB; app pages (28 modules) ~383 kB; components (34) ~198 kB; react-router ~95 kB; query-core ~70 kB; lucide icons ~44 kB; `web/src/api` ~34 kB; react ~17 kB; `shared/src` ~14 kB.

- `app.css` (3,501 lines): no `@import`, no web fonts, one data URI. No render-blocking third-party resources.
- nginx serves `/assets` with `expires 1y`. `gzip_types` lists `application/javascript`; whether nginx 1.26 on UBI9 maps `.js` to `text/javascript` (and so skips gzip) was not verified (FE-18).

**After Batch N** (`npm run build -w web`; details and B-9 in the Implementation log of [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md)):

| What `index.html` loads | Raw | gzip |
|---|---|---|
| `assets/index-*.js` (the app shell and the user pages) | 140.89 kB | 39.15 kB |
| `assets/vendor-*.js` (React, React DOM, the router, the query client) | 297.70 kB | 92.98 kB |
| `assets/hooks-*.js` (the API hooks of `web/src/api`, shared with the pages fetched on demand) | 48.41 kB | 15.56 kB |
| `assets/rolldown-runtime-*.js` | 0.59 kB | 0.36 kB |
| **Total** | **487.6 kB** | **148.1 kB** |

Each administration and metrics page is a chunk of its own, fetched when first opened (6–24 kB raw; the form editor is the largest, 24.28 kB, 7.50 kB gzip). FE-18 was checked with a real nginx (1.24 here): upstream's MIME table, and 1.26's, map `.js` to `application/javascript`, so the scripts were already gzipped, at nginx's default level 1. The UBI9 image's own table was not checked here; a CI check now fetches the main script from the image and fails unless it is gzipped and sent with `immutable`.

## 4. Findings

Full functional entries are in [BUG_REPORT.md](BUG_REPORT.md); performance entries are in [PERFORMANCE_REPORT.md](PERFORMANCE_REPORT.md).

| ID | Severity | Confidence | Component | Lifecycle or performance aspect | Remediation |
|---|---|---|---|---|---|
| FE-01 | High | Confirmed | `Modal` (`ui.tsx:166-182`) | The effect re-runs on every parent render (unstable `onClose` dependency), so focus jumps and keystrokes land in the wrong field | Keep `onClose` and `dismissible` in refs; dependencies `[open]` |
| FE-02 | Medium | Confirmed | `useJob` / `useJobs` (`hooks.ts:543-561`) | Polling never stops after a 404; continues in hidden tabs (`refetchIntervalInBackground`) | Stop on error status; poll in the background only while a job is active |
| FE-03 | Medium | High | `ImportDialog` | Controls stay active during an in-flight mutation; `reset()` drops the result; double import possible | Disable everything and make the dialog non-dismissible while pending |
| FE-04 | Medium | Confirmed | `shared/src/validation.ts` | JavaScript regex dialect differs from Java; valid input is blocked in the browser | `u` flag; skip the client check on compile error; dual-engine lint |
| FE-05 | Medium | High | `DirectorySearchSelect` | Debounce plus `placeholderData` means Enter selects a stale result | Ignore Enter until results match the current query |
| FE-06 | Low | High | `useBackgroundQuery` | Job result written under a new key after the key changes | Track `{key, job}` |
| FE-07 | Medium | Confirmed | `App.tsx`, `vite.config.ts` | No route-level code splitting; every user downloads admin and metrics code; each deploy invalidates all of it | `React.lazy` for `/admin/*` and `/metrics/*`; a `vendor` chunk; reload once on a chunk-load error |
| FE-08 | Low | Confirmed | Downloads (`hooks.ts:523, 771, 897`) | Bypass the session and license handlers; `blob()` buffers large exports | Shared error handler; navigation download |
| FE-09 | Low | High | Form and definition editors | "Not found" flashes after create | Seed or await the cache before navigating |
| FE-10 | Low | High | DirectoryPage, AuditPage | Inputs are not re-synced from the URL | Effect syncing from the URL |
| FE-11 | Low | Potential | SchemaPage | Filter, sort and render all rows per keystroke | `useDeferredValue` + memoization |
| FE-12 | Low | Confirmed | `shared/src/dn.ts`, `DnBrowser` | DN edge cases; root check compares raw strings | Fix the parser; add tests |
| FE-13 | Low | High | GroupsPage Withdraw | No pending or disabled state | `loading`/`disabled` |
| FE-14 | Low | High | Dashboard editor | Reorder re-evaluates every widget | Order-independent key |
| FE-15 | Low | Confirmed | GroupPage, DirectoryPage | Error vs empty states conflated | `ErrorAlert`; clamp the page |
| FE-17 | Info | Confirmed | EntryPage, ImportDialog | Unhandled promise rejections | `.catch` |
| FE-18 | Info | Potential | nginx | `text/javascript` missing from `gzip_types`; no `immutable` | Verify with curl; add the type |
| BUILD-01 | Medium | Confirmed | Lockfile | react-router 7.18.4 advisories fail the CI audit gate | Patch bump to 7.18.5 |

### FE-07 code-splitting proposal

```tsx
// web/src/App.tsx
const AdminRoutes = lazy(() => import('./pages/admin/AdminRoutes'));
const MetricsRoutes = lazy(() => import('./pages/metrics/MetricsRoutes'));
<Route path="/admin/*" element={<Suspense fallback={<Spinner />}><AdminRoutes /></Suspense>} />
```

```ts
// web/vite.config.ts
build: { rolldownOptions: { output: { advancedChunks: { groups: [
  { name: 'vendor', test: /node_modules[\\/](react|react-dom|react-router|react-router-dom|scheduler|@tanstack)[\\/]/ },
] } } } }
```

Add an error boundary that reloads once on `ChunkLoadError`, to cover an old `index.html` after a deploy.

**Acceptance:** the initial JS for `/` (non-admin) is smaller than today's 188 kB gzip (measure the actual figure; no target is promised without measurement), and the a11y e2e suite passes.

**Batch N:** met. Per-page chunks instead of the two route groups above, and `codeSplitting.groups` (the current name of `advancedChunks`). The initial JS is 148.1 kB gzip by Vite's count (191.58 kB after Batch M); through nginx at the new level it was 149.4 kB on the network against 230.0 kB at the old level; the a11y suite passes 66 of 66. The error boundary catches any page error, not only a failed chunk.

## 5. Large data rendering

These paged views are paged on the server:
- directory entries (but see ENT-08: at most 1000 per query);
- audit (paged, but scanned in full on the server, AUD-02);
- analysis findings;
- group members.

No client-side processing of unbounded datasets was found. The only client-side full-list rendering is SchemaPage (FE-11), which is bounded by schema size.

## 6. Checked and OK

- **CSRF:** the header is sent on every non-GET request, including the raw download POST.
- **Unsafe content:** no `dangerouslySetInnerHTML`, no `eval`. External links use `noopener noreferrer`. URL fields are limited to http(s), mailto and tel.
- **Storage:** `localStorage` holds only the last directory id.
- **Secrets:** queries holding secrets use `gcTime: 0` and are reset.
- **CSV export:** formula-injection guard.
- **Searches:** debounced, with the input in the cache key.
- **Cleanup:** timers, listeners and observers are cleaned up.
- **Polling:** license and audit polling pause while the tab is hidden. Background polls send `X-DSP-Background` and do not extend the idle timeout.
- **Rendering:** list keys are stable.
- **Headers:** a CSP and security headers are present in nginx.

## Second pass (2026-12-22, revision `2d1cf59`, release `v0.0.15`)

The sections above describe revision `5792c26` and the fixes made since. Two reviewers read the whole frontend at `2d1cf59`: one all 28 pages with the hooks and shell, one every shared component, the API client and the shared validation package. Nothing was run in a browser in this pass; claims about rendering rest on reading the code plus probes that rendered the real components or ran the real functions under Node. Finding identifiers start with `P2-`.

### P2.1 Library inventory (unchanged in substance)

The portal still loads no jQuery, DataTables, Bootstrap, Select2, charting library, date picker, rich-text editor or other plugin. Its runtime dependencies are React 19.3.1 with react-dom, react-router 7, TanStack Query 5 and the repository's own `@dsp/shared` package; charts, dialogs, tables, drop-downs and toasts are the repository's own components. So the plugin lifecycle questions (double initialisation, missing destroy, detached nodes, global namespace conflicts) apply to the portal's own components, and are answered in the findings below and in the first pass's §4 and §6.

| Area | Version at `2d1cf59` | Notes |
|---|---|---|
| React, react-dom | 19.3.1 | one copy; no second version in the bundle |
| react-router-dom | 7.18.5 | route-level `lazy` for admin and metrics pages (Batch N) |
| TanStack Query | 5.104.2 | one `QueryClient` created in `main.tsx` |
| Vite (build only) | 8.3.4 (8.3.8 since Batch P2-F) | advisory against its dev server: P2-BUILD-01 in SECURITY_REPORT, fixed by the patch release |
| vitest 5, jsdom 25.0.1 (tests only) | | advisory against `parse5` through `jsdom`: P2-BUILD-01; open, `jsdom` 31 was tried in Batch P2-F and 4 of 312 tests fail on it |
| Playwright 1.56.1 (accessibility run only) | | |
| TypeScript 7 | | |

**Bundle at `2d1cf59` (production build by the lead):** entry `index` 141.71 kB (39.37 kB gzip), `vendor` 297.70 kB (92.98 kB gzip), `hooks` 49.35 kB (15.88 kB gzip), CSS 48.99 kB (10.41 kB gzip); admin and metrics pages load on demand. P2-FEC-17 records what is in the entry chunk and what to measure before splitting further.

### P2.2 Lifecycle, duplicate requests and cleanup: what this pass found

- **No leak of listeners, timers or detached nodes was found** in the components read; effects that subscribe also unsubscribe, and the job watcher stops its timer. This agrees with the first pass's browser measurement (no growth over 150 navigations), which was not repeated.
- **Requests that are superseded are not cancelled** (P2-FEC-07 and P2-FEP-04, in PERFORMANCE_REPORT): the browser stops listening, the server keeps computing, and limiters then refuse the request the user wants.
- **State kept across a route change** (P2-FEP-01, P2-FEP-05, P2-FEP-07, P2-FEP-11, in BUG_REPORT): editors and pickers keep the previous item's or directory's state when only the URL parameter changes.
- **Actions that can start twice, dialogs that close while a change is in flight, no unsaved-changes guard, no focus containment in `Modal`, no error boundary around the shell:** the six findings below.
- **Large data:** editing a multi-valued field with thousands of values freezes the tab (P2-FEC-02, quadratic dirty check), and a field pattern the server accepts can freeze the tab on Save (P2-FEC-03); both are in PERFORMANCE_REPORT.
- **Browser and server validation still differ** in two places that block valid input or lose typed text (P2-FEC-04, P2-FEC-05, in BUG_REPORT).

### P2.3 Findings in this report

| ID | Finding | Severity | Confidence | Against the first audit | Effort |
|---|---|---|---|---|---|
| P2-FEC-09 | Dialogs can be closed while their change is in flight; the result is then dropped without a message | Low | Confirmed | Fix incomplete (FE-03) | S |
| P2-FEC-10 | `Modal` does not contain keyboard focus, and Escape pressed in a combobox inside a dialog closes the whole dialog | Low | Confirmed | New | S |
| P2-FEC-14 | No error boundary around the shell, and a 2xx answer that is not JSON is handed to the callers as data | Low | Confirmed | New | S |
| P2-FEP-16 | Actions without a pending state can be started twice (FE-13 class) | Low | Confirmed | Fix incomplete (FE-13) | S |
| P2-FEP-17 | No editor warns before discarding unsaved changes, and configuration saves are last-write-wins | Low | Confirmed | First-pass gap | S–M (guard), M (conflict check) |
| P2-FEC-17 | Library inventory and entry chunk: nothing to fix, and what to measure | Informational | Confirmed | Inventory | – |

Frontend findings placed in other reports: BUG_REPORT has P2-FEC-01, P2-FEC-04, P2-FEC-05, P2-FEC-08, P2-FEC-11, P2-FEC-12, P2-FEC-13, P2-FEC-15, P2-FEC-16, P2-FEP-01, P2-FEP-02, P2-FEP-03, P2-FEP-05, P2-FEP-06, P2-FEP-07, P2-FEP-08, P2-FEP-09, P2-FEP-11, P2-FEP-12, P2-FEP-13, P2-FEP-14, P2-FEP-15, P2-FEP-18; PERFORMANCE_REPORT has P2-FEC-02, P2-FEC-03, P2-FEC-07, P2-FEP-04, P2-FEP-10; SECURITY_REPORT has P2-FEC-06.

### P2.4 Findings (full format)

The line "Classification (lead)" is the audit's rating. Probe names in evidence lines refer to throwaway programs that were not committed.

#### P2-FEC-09: Dialogs can be closed while their change is in flight; the result is then dropped without a message

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. Fix incomplete (FE-03).
- **Status:** fix incomplete for FE-03 (the same defect class; FE-03 fixed `ImportDialog` only)
- **Remediation:** **Fixed in Batch P2-I** (`13a79e4`): the bulk member change, the request to join a group and the decision dialogs (one request or several) are not dismissible, and their Cancel is disabled, until the server has answered, as the import dialog already was. Tests in `components/__tests__/modal-focus.test.tsx`.
- **Category / Severity / Confidence:** Functional bug, lost feedback / Low / Confirmed by code analysis, including the installed TanStack source for what `reset()` does.
- **Location:** `web/src/components/MembersCard.tsx:49-52`, `:76-97` (bulk member change); `web/src/components/groups/GroupParts.tsx` `RequestAccessDialog` (`close`, lines 111-116) and `DecisionDialog` (same pattern).
- **What happens:** While "Apply" is pending (a bulk member change on a large group takes seconds on the server), Escape, the backdrop, the close button and Cancel all call `close`, which calls `change.reset()`. `reset()` detaches the observer from the running mutation, so the per-call `onSuccess` (toast, clearing the text areas) and the error display never run. The change is applied or fails on the server and the user is told neither. The text areas keep their lines, which invites applying them again.
- **Root cause:** `Modal` is dismissible while a mutation is pending, and `close` resets the mutation.
- **Impact:** Membership and access-request changes without confirmation of the outcome. A silent failure leaves the user believing access was changed.
- **Code excerpt:**
  ```ts
  const close = () => {
    setOpen(false);
    change.reset();
  };
  ```
- **Recommended fix:** As in `ImportDialog`: `dismissible={!change.isPending}`, disable Cancel while pending, and do not call `reset()` while pending. A small shared helper for "dialog with a mutation" would cover all of them.
- **Effort / Regression risk:** S / Low.
- **Regression test:** extend `modal-focus.test.tsx` / `form-races.test.tsx`: with the mutation unresolved press Escape, expect the dialog still open; resolve, expect the toast.
- **Evidence:** `mutationObserver.js`: `reset()` does `this.#currentMutation?.removeObserver(this); this.#currentMutation = void 0;` and per-call callbacks are invoked from `#notify` only for an attached observer.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEC-10: `Modal` does not contain keyboard focus, and Escape pressed in a combobox inside a dialog closes the whole dialog

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. New.
- **Status:** new (FE-01 fixed the focus jump; containment was not covered)
- **Remediation:** **Fixed in Batch P2-I** (`af0b0b7`): Tab and Shift+Tab go round inside the dialog on top; a picker that closed its list on Escape marks the key press as handled and the dialog ignores it. Tests in `components/__tests__/modal-focus.test.tsx`. In a browser (Chromium): of 30 Tab and Shift+Tab presses in the import dialog none left it (TESTING_AND_BENCHMARK_PLAN §7.16).
- **Category / Severity / Confidence:** Accessibility and functional bug / Low / Confirmed by code analysis; not run with a keyboard or screen reader.
- **Location:** `web/src/components/ui.tsx:147-210` (`Modal`); `web/src/components/FieldInput.tsx:248-249` and `web/src/components/DirectorySearchSelect.tsx:88` (Escape handlers without `stopPropagation`); affected dialogs include the schema editors (`SchemaPage.tsx`, `TagSelect` inside `Modal`).
- **What happens:**
  1. The dialog declares `aria-modal="true"` but the page behind it is neither inert nor excluded from the tab order. Tab leaves the dialog into the covered page, where links and buttons can be activated unseen. During a non-dismissible import this is a way to navigate away from it.
  2. In a dialog with a chip picker, Escape first closes the suggestion list (the picker's own handler) and the same key event then reaches `Modal`'s document listener, which closes the dialog. In the schema attribute and object-class editors the dialog's state is local, so the definition being typed is lost.
- **Root cause:** No focus trap; the Escape handlers do not coordinate.
- **Impact:** Keyboard and screen-reader users; loss of a dialog's content on a routine key press.
- **Code excerpt:**
  ```ts
  const onKey = (e: KeyboardEvent) => {
    if (e.key === 'Escape' && dismissibleRef.current) onCloseRef.current();
  };
  document.addEventListener('keydown', onKey);
  ```
  ```ts
  } else if (e.key === 'Escape') {
    setOpen(false);
  }
  ```
- **Recommended fix:** In `Modal`, trap Tab and Shift+Tab within the dialog (or render it in a portal and set `inert` on the app root while open), and ignore Escape when `e.defaultPrevented`. In the two pickers, when the list is open, call `e.preventDefault()` and `e.stopPropagation()` on Escape.
- **Effort / Regression risk:** S to M / Low.
- **Regression test:** `modal-focus.test.tsx`: Tab from the last control returns to the first; Escape with an open suggestion list closes the list and leaves the dialog open.
- **Evidence:** code above; `docs/audit` records no decision about focus containment.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEC-14: No error boundary around the shell, and a 2xx answer that is not JSON is handed to the callers as data

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. New.
- **Status:** new (hardening; FE-07 added the boundary around page content only)
- **Remediation:** **Fixed in Batch P2-I** (`89d144a`): a 2xx answer whose body is not JSON is an error (`ApiError` with the code `unexpected_answer`, "Unexpected answer from the server"), and the application has an error boundary of its own around the bell, the menu, the banners and the sign-in page. Checked against the API: no endpoint the JSON client calls answers 2xx with anything but JSON or no body; the four that answer with text (the three exports and the schema export) are fetched as files. Like every failure that is not a 4xx, such an answer is asked for twice more before it is shown (about 3 s). Test: `components/__tests__/shell-errors.test.tsx`. In a browser: a list answered with an HTML page and status 200 shows the message, with no page error.
- **Category / Severity / Confidence:** Reliability / Low / Potential: the two code facts are certain; no trigger inside the product's own deployment was found.
- **Location:** `web/src/main.tsx` (no boundary above `App`); `web/src/components/Layout.tsx:261-263`, `:312` (`PageFrame` wraps the page only); `web/src/api/client.ts:57-65`, `:72`.
- **What happens:** `request` parses the body as JSON and, if that fails, returns the raw text as `T`. If something in front of the API answers 200 with HTML (a gateway's re-authentication page, a maintenance page, a captive portal), `useJobs` receives a string and `JobsMenu` calls `list.filter(...)` on it. `JobsMenu`, the sidebar, `SiteBanners`, `LicenseGate` and the login page are outside any error boundary, so a throw there unmounts the whole app and leaves a blank page with no way back.
- **Recommended fix:** In `request`, treat a 2xx whose body is not JSON (when the caller expects JSON) as an `ApiError` ("Unexpected answer from the server"). Add one root boundary around `App` with the same "Reload" screen `PageFrame` uses.
- **Effort / Regression risk:** S / Low.
- **Regression test:** vitest: `/api/jobs` answering 200 `text/html` leaves the layout rendered and the jobs menu empty.
- **Evidence:** code read as listed.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEP-16: Actions without a pending state can be started twice (FE-13 class)

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S. Fix incomplete (FE-13).
- **Status:** fix incomplete for FE-13 (its fix covered "Withdraw" loading on GroupPage; the same class remains elsewhere).
- **Remediation:** **Fixed in Batch P2-I** (`ab23deb`): one export runs at a time on the directory list, the audit log and an entry's members; the export of a group's members and "Send test event" wait for their answer; "Withdraw request" and "Join" stay pending until the lists they are in have been read again. Test: `components/__tests__/double-submit.test.tsx`. Seen and left: the other changes of a group (leave, owners, members, the decisions) ask for their lists again without waiting for them; no double action was shown for them.
- **Category / Severity / Confidence:** Double submit / **Low** / **Confirmed by code analysis**.
- **Locations:**
  - `pages/admin/AuditPage.tsx:426-431` and `pages/DirectoryPage.tsx` export buttons: `loading={exporting === 'csv'}` disables only the button that was pressed; the other format can be started while the first runs. On the audit page each export is a full scan holding one of the two search places (P2-FEP-04), so CSV + NDJSON together block every other audit search.
  - `pages/GroupPage.tsx:408-415` "Export CSV" of members: no pending state at all; every click starts another full member read and download.
  - `pages/admin/IntegrationsPage.tsx:433` "Send test event": no pending state; each click queues another delivery.
  - `pages/GroupsPage.tsx:93-94` and `pages/GroupPage.tsx:150` "Withdraw": `loading={cancel.isPending}` ends when the POST returns, but the hook's `refresh` does not return the invalidation promise, so the button is shown again with the old `pendingRequestId` until the group list has been refetched; a second click posts a cancel for a request that is already cancelled (the store's `close` is documented to answer 409 for a request no longer pending; the exact message was not verified), so an error toast follows the success toast.
- **Recommended fix:** one `exporting` flag disabling both buttons; `useMutation` (or a local `busy` state) for the member export and the test event, with `loading`/`disabled` on the button; return the promise from `refresh` (`return Promise.all([qc.invalidateQueries(…), …])`) so the mutation stays pending until the lists are fresh.
- **Effort / Regression risk:** S / Low. **Evidence:** read the four pages and `GroupParts.tsx`.
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEP-17: No editor warns before discarding unsaved changes, and configuration saves are last-write-wins

- **Classification (lead):** severity **Low**, confidence **Confirmed**, effort S–M (guard), M (conflict check). First-pass gap.
- **Status:** first-pass gap; neither is recorded as a deliberate trade-off in `docs/audit` (grep for unsaved/leave/beforeunload and for a conflict check on forms, definitions, dashboards, analyses found nothing).
- **Remediation:** **Fixed in part in Batch P2-I** (`f8380e1`): part (a), the guard: while an editor has unsaved changes the browser asks before the tab is closed or reloaded, and a link of the application opens "Leave without saving?" first (`components/UnsavedGuard.tsx`). Covered: the form, directory definition, analysis and dashboard editors and the entry forms (edit, create, my profile, new group); what is typed into the form builder's preview is not guarded. Not covered: the browser's Back and Forward buttons (the router in use cannot hold them back), and "Sign out", which is a button and not a link. Part (b), the conflict check on configuration saves (two administrators saving over each other), is server work and **stays open**. Test: `components/__tests__/unsaved-guard.test.tsx`. In a browser: an untouched form editor is left at once; a changed one asks, Cancel keeps the text, "Leave without saving" goes on.
- **Category / Severity / Confidence:** Reliability, lost work / **Low** / **Confirmed by code analysis**.
- **Location:** `FormEditorPage`, `DefinitionEditorPage`, `AnalysisEditorPage`, `DashboardEditorPage`, `EntryPage`/`CreateEntryPage` (`EntryForm`), `SchemaPage` editor modals (dismissible by Escape/backdrop while typing); backend `AdminFormsController`, `AdminDefinitionsController`, `AdminDashboardsController.update`, `AdminAnalysisController.update` (no version or `If-Match`; only directory entries have the ENT-11 version check).
- **What happens:** (a) a long form definition or dashboard being edited is lost without a question on any in-app navigation: a menu click, the Back button, a "View" link in a job toast (which appears on its own while the user is typing), or the page-chunk reload recovery of `lazyPage` after a deployment (one automatic `location.reload()`); there is no `beforeunload` handler and no router blocker. (b) two administrators editing the same form, definition, dashboard or analysis overwrite each other without notice: the second Save replaces the first in full, because the PUT carries the whole object and the server compares nothing. With more administrators and longer editing sessions the chance grows.
- **Recommended fix:** (a) a small `useUnsavedGuard(dirty)` hook: `beforeunload` while dirty, plus a confirm on in-app navigation (with `BrowserRouter`, intercept via a shared `navigate` wrapper or move to a data router for `useBlocker`); (b) send the loaded `updatedAt` with the PUT and answer 409 when it differs (the entry form's conflict dialog can be reused). (b) is back-end work for the config slice.
- **Effort / Regression risk:** (a) S–M / Low; (b) M / Medium. **Regression test:** vitest: dirty editor + `beforeunload` event → `preventDefault` called; backend test: two PUTs with the same base `updatedAt`, second is 409.
- **Evidence:** read the editors, `lazyPage.ts`, `PageFrame.tsx`, the four controllers' update methods; `grep -rn "If-Match|PRECONDITION" backend/…/web` (only `DirectoryController`).
- **Lead verification:** Code analysis by the reviewer.

#### P2-FEC-17: Library inventory and entry chunk: nothing to fix, and what to measure

- **Classification (lead):** severity **Informational**, confidence **Confirmed**, effort –. Inventory.
- **Status / Severity:** Informational. The build was not run, as instructed.
- **Remediation:** **Nothing changed (looked at in Batch P2-I, 2026-12-23):** nothing to fix, as the finding says. Four of its five measurements were made on the build of this batch (TESTING_AND_BENCHMARK_PLAN §7.16): (1) `index` 148.28 kB, `vendor` 296.15 kB, `hooks` 57.60 kB (gzip 41.2, 91.5 and 18.8 kB), against the recorded 140.89, 297.70 and 48.41 kB; (2) the string `set-cookie` does not occur in the `vendor` chunk, so the router's cookie parsing is not shipped; (3) `index.html` preloads `vendor` and `hooks` with `modulepreload`; (4) the sign-in page loads 502,468 characters of script and runs 117,330 of them (23.4 %: `vendor` 29 %, `index` 16 %, `hooks` 14 %). (5) Splitting `api/hooks.ts` into user and administration modules was not tried: it is 18.8 kB of the first load after compression, and no measurement shows that the split would be noticed.
- **Inventory (root `package-lock.json`, lockfile version 3, 246 packages).** Runtime packages: `react` and `react-dom` 19.3.1, `scheduler` 0.28.0, `@tanstack/react-query` and `query-core` 5.104.2, `react-router` and `react-router-dom` 7.18.5 (BUILD-01's bump is in place), `lucide-react` 1.57.0, and the router's `cookie` 1.1.1 and `set-cookie-parser` 2.7.2. No unused runtime dependency. Duplicated versions exist only among development tools (`dom-accessibility-api`, `ansi-styles`, `supports-color`, `rrweb-cssom`, `fsevents`). One deprecation notice, development only: `whatwg-encoding` 3.1.1 through `jsdom`. No date, chart, table, form or validation library. I could not check advisories (no network); several of these versions are newer than what I can vouch for from memory.
- **Entry chunk, by reasoning from `App.tsx` and `vite.config.ts`.** Eager: login, home, directory list, entry and create, profile, groups, group, new group, sponsored, "not licensed", the layout with `JobsMenu`, and everything they import (`EntryForm`, `FieldInput`, `DirectorySearchSelect`, `MembersCard`, `ImportDialog`, `GroupParts`, `shared/validation.ts`, `shared/dn.ts`). Lazy: 13 administration and 5 metrics pages, with the charts, `WidgetEditor`, the analysis components and `DirectorySearchConfig`. Two things are eager although only administrators need them: the whole of `api/hooks.ts` (one module, so the administration hooks cannot be split off; the first pass measured it as a 48 kB shared chunk), and `shared/schema.ts` (`SchemaIndex`, `lintForm`), which the barrel `shared/src/index.ts` re-exports and which lazy pages import from wherever the entry put it. `lucide-react` is not in the `vendor` group, which is right: icons are tree-shaken into the chunks that use them.
- **What the lead should measure:**
  1. `vite build` sizes against the recorded 140.89 kB (index), 297.70 kB (vendor), 48.41 kB (hooks).
  2. Whether `vendor` contains the router's server-side parts (`cookie`, `set-cookie-parser`, its data-router runtime) with a bundle visualiser. If so, importing from `react-router` instead of the `react-router-dom` re-export changes nothing; only narrower imports would.
  3. Whether `index.html` preloads `hooks-*.js` and `vendor-*.js` (`modulepreload`), so that they do not add a round trip after the entry.
  4. Chrome's Coverage panel on the login page: how much of the entry an unauthenticated visitor executes.
  5. Whether splitting `hooks.ts` into user and administration modules moves a meaningful part of the 48 kB out of the first load.
- **Lead verification:** Build numbers are the lead's (see the bundle table).

### P2.5 After Batch P2-I (2026-12-23)

The six findings of this report, and the sixteen frontend findings placed in BUG_REPORT and PERFORMANCE_REPORT that were still open, were worked on in Batch P2-I (R2-5.3; code commits `aa145b8` to `84553d8`). Each finding has its remediation line; the batch's log is in REMEDIATION_PLAN, its results in TESTING_AND_BENCHMARK_PLAN §7.16.

**Libraries.** Nothing was added, removed or upgraded. The one new module is the application's own `components/UnsavedGuard.tsx`.

**Lifecycle and clean-up, as it stands now.**

| Component | What it registers | When it lets go |
|---|---|---|
| `UnsavedGuard` (new) | `beforeunload` on the window and a capture-phase `click` on the document, only while its editor has unsaved changes | When the changes are saved or undone, and when the editor goes away |
| `Modal` | A `keydown` handler that keeps Tab inside the dialog on top and closes it on Escape, unless a picker inside already handled the key | With the dialog |
| `DirectorySearchSelect` | Its close-on-blur timer | Now also when the focus comes back (it ran on, and closed the list under the cursor) |
| `saveBlob` | An object URL for the downloaded file | After 40 s (was 1 s) |
| `useOptionLabels` | One cached request per 50 values of a field | With the query cache, as before; a changed list asks only for what is new |
| Session end (`lib/auth.tsx`) | One check of the session per ended session | A burst of 401 answers no longer starts one each |

**Duplicate requests removed.** The list of jobs is asked for again alone on cancel, "seen" and dismiss, not together with every job and result a page shows. A license status that failed is not asked for again by every part of the page that appears. Exports, "Send test event", "Withdraw request" and "Join" cannot be started a second time while the first is on its way.

**Bundle.** 714,283 bytes of JavaScript against 705,090 before the batch (+1.3 %). The entry chunks and what the sign-in page runs of them are in TESTING_AND_BENCHMARK_PLAN §7.16 (P2-FEC-17's measurements). The first load was not measured again through nginx; the batch adds about 9 kB of script before compression.

**In a browser.** The second pass had run nothing in a browser. Ten checks were run in Chromium for this batch (dialog focus, the unsaved-changes question, failed and unexpected answers, a session's end, the license status, the sign-in page during a directory outage), and the accessibility suite passes (66 of 66).

**Still open in the frontend.** P2-FEP-17 part (b), the conflict check on configuration saves (it needs the server). Labels for very large multi-valued fields are still asked for every value (P2-FEC-08). The six small observations listed in the batch's log.

### P2.6 After Batch P2-J (2026-12-23)

No finding of this report was in the batch; it changed the accessibility suite (P2-TEST-12) and, through it, four style rules and three components.

**Libraries.** Nothing was added, removed or upgraded.

**The accessibility suite, as it stands now.** 47 tests a run, in three runs: light, dark, and a window 320 × 640 CSS pixels (33 tests in two runs before). Each page is scanned once something that arrives with its data is on screen. A visible error message fails the check unless the test expects it. A page that scrolls sideways fails in every run. New: sponsored entries, the explorer, a directory's overview, a dashboard and its editor, both analyses with results, a background run's message and the tasks panel, the question before deleting an entry, the open menu, and three states drawn from replaced API answers (the consent notice, sign-in after a session timed out, the page shown without a license).

**Found by it, and fixed.**

| What | Where | Fix |
|---|---|---|
| Six pages scrolled sideways at 320 px (P2-FEP-19, BUG_REPORT) | `styles/app.css`: the profile card, hidden column headings in scrolling tables, the one-column form grid, the permission controls | Four style rules; on the profile card each label stands above its value below 560 px |
| Three tables scroll in a box the keyboard cannot reach (axe `scrollable-region-focusable`, serious) | `components/analysis/CompareResults.tsx`, `components/analysis/QualityResults.tsx`, `pages/admin/LdapDirectoriesPage.tsx` | The box is a focusable region with a name |

**Still open in the frontend.** As after Batch P2-I: P2-FEP-17 part (b), P2-FEC-08's remainder, and the six small observations. The suite fails only on serious and critical violations, runs in Chromium only, and does not visit "page not found", the administration pages without a license, error messages, the other tabs of the audit and integrations pages, or the "new" forms of the editors.

### P2.7 Final verification (Stage 9, 2026-12-23)

- **Bundle.** Entry 148.27 kB (41.59 kB gzip), vendor 296.14 kB (92.48 kB gzip), hooks 57.59 kB (18.94 kB gzip), style sheet 49.23 kB (10.46 kB gzip), and 28 script files loaded on demand (largest 25.09 kB). Every visit loads 502.00 kB of script against 488.76 kB at the release (+2.7 %; 153.01 kB against 148.23 kB after gzip) and 665.23 kB in one file at the first audit. The vendor chunk shrank slightly; no library was added in the second pass.
- **Advisories.** None in what ships. Two against development packages (`parse5` and, through it, `jsdom`, the test environment), as after Batch P2-F.
- **Tests.** 413 web tests, 20 runs in a row; the accessibility suite 141 of 141 in Chromium, light, dark and 320 px wide.
- **Still open.** As in P2.6. Not verified: any browser but Chromium, phones, text zoom, Interaction to Next Paint.
