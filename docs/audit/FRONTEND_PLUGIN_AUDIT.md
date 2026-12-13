# Frontend Plugin and Library Audit

Audit date: 2026-12-12, revision `5792c26`. Scope: `web/` (React SPA), `shared/src` (shared TypeScript helpers), the nginx templates and the Vite build.

**Remediation status:** the findings below describe the audited revision. Batch A fixed FE-01. Batch D fixed FE-02, FE-03, FE-05, FE-06 and FE-13, and FE-08's session and license handling (downloads are still buffered with `blob()`). Batch M fixed FE-04 and FE-12: field patterns are translated to JavaScript or left to the server's check, DNs are parsed as the server parses them, and the DN browser's *Up* compares DNs. `@dsp/shared` now has tests (the parity fixture, `dn.test.ts`). Batch N fixed FE-07 and FE-18: the administration and metrics pages are fetched when first opened, React and the router are a vendor chunk kept across releases, a tab whose page file is gone after a release reloads once, and nginx compresses at level 5 and sends `immutable` for hashed files. FE-18's `text/javascript` gap was not live with upstream nginx's MIME table (section 3). Batch R fixed FE-09, FE-10, FE-11, FE-14, FE-15 and FE-17: search boxes follow the URL, a created form or definition opens at once, errors and a page past the end are shown as such, failed copies are reported, the schema filter filters a step behind the typed text (B-13), and ad-hoc chart results no longer depend on the charts' order or display fields. The duplicate first-load requests (row "Duplicate requests" below) were not reproduced: the production build asks for each endpoint once. Each fix has regression tests except FE-13 and FE-18 (a CI check instead); see the Implementation log in [REMEDIATION_PLAN.md](REMEDIATION_PLAN.md).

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
