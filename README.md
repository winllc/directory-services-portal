# Directory Services Portal

A web frontend for LDAP directories with custom (non-standard) schemas. Administrators set up
**forms** for any object class, publish them as **directory definitions** scoped to a namespace
(read/write or read-only "white pages"), and grant **read/write permissions** to specific users
and groups. Every user gets a **My profile** page that shows where they appear across all
directories, and lets them edit fields marked self-service. **Metrics** turn any directory into
statistics and charts, and **data analysis** compares directories with each other and checks
them for correct and unique values.

```
┌──────── web (React + Vite) ─────────┐        ┌────── backend (Spring Boot 4, Java 21) ──────┐        ┌──────────┐
│ directories · entry CRUD · profile  │  /api  │ Spring Security sessions · LDAP-bind login   │  LDAP  │  LDAP    │
│ admin: schema · forms · definitions │ ─────▶ │ permissions · namespace scoping · validation │ ─────▶ │  server  │
│        · permissions                │        │ UnboundID LDAP SDK · JSON config store       │        │          │
└─────────────────────────────────────┘        └──────────────────────────────────────────────┘        └──────────┘
```

Browsers can't speak LDAP, so a Spring Boot API sits in between. It talks to the directory with a
pooled service-account connection ([UnboundID LDAP SDK](https://github.com/pingidentity/ldapsdk))
and enforces the portal's own permissions.

The **API** (`backend/`) and the **web client** (`web/`) are built and deployed separately:
- The API is a Spring Boot jar (or the `backend/Dockerfile` image) that serves only `/api`.
- The web client is a static React build. The `web/Dockerfile` image serves it with nginx and
  forwards `/api` to the API. The browser therefore sees a single origin, so the session cookie
  (`SameSite=Strict`) and the CSRF header work without any CORS configuration.

If you host the client elsewhere, route `/api` on the same origin to the API in the same way.

## Install

Customers install the portal in one of two supported ways, both from a release (see
[Releases](#releases)):

- **The release package**: the signed download for a host with Docker
  (`directory-services-portal-<version>.tar.gz`: images, compose files, `env.template`,
  `install.sh`, `upgrade.sh`, `portal.sh`), or for a Linux host with systemd and no containers
  (`directory-services-portal-<version>-native.tar.gz`: the API jar, the web client, a systemd
  unit, an nginx site and `install.sh`).
- **The Helm chart**: `oci://ghcr.io/winllc/charts/directory-services-portal` for Kubernetes and
  OpenShift (also in the download as `directory-services-portal-<version>.tgz`). See
  [`deploy/helm/directory-services-portal/README.md`](deploy/helm/directory-services-portal/README.md).

The installation guide covers both: <https://winllc.github.io/ens-apps-documentation/directory-services-portal/install/>.

```bash
# Docker or Podman host: verify the download (see Releases), then
tar xzf directory-services-portal-<version>.tar.gz && cd directory-services-portal-<version>
./install.sh                     # HTTP on 127.0.0.1:8080 (this host only); for the network --https 8443
                                 # (Secure cookie, X.509 sign-in); --bind 0.0.0.0 (plain HTTP, behind TLS only), --no-publish
vi .env                          # LDAP connection and administrators
./portal.sh up                   # also: status, logs, backup, restore, license, down

# Linux host without containers (Java 21+, systemd, optionally nginx)
tar xzf directory-services-portal-<version>-native.tar.gz && cd directory-services-portal-<version>-native
sudo ./install.sh && sudo vi /etc/directory-services-portal/portal.env && sudo systemctl restart directory-services-portal
# nginx serves 127.0.0.1:8080 (NGINX_LISTEN in portal.env): put TLS in front to serve the network

# Kubernetes / OpenShift
helm install dsp oci://ghcr.io/winllc/charts/directory-services-portal --version <version> \
  -n dsp --create-namespace -f my-values.yaml
```

Each package has its own README (`deploy/package/docker/README.md`,
`deploy/package/native/README.md` in this repository), a `VERSION` and `SHA256SUMS`, which the
installers verify. Building from source, the demo compose stack in this repository and
`docker build` are for development only (see [Development](#development)).

### Upgrade notes: governed requests, imports, end dates and the shared database

No new required setting and no database migration. What an installation notices:

- **Governed group requests** (`GOVERNANCE_URL` set):
  - A request the console gave no answer for is **kept and sent again** under the same
    `Idempotency-Key` (before: removed, so a second click could make a second request in the
    console). The user is told so (502). See *Group access*, governed mode.
  - A request the console answers "not found" for is cancelled at the **second** 15-minute run
    that gets that answer, not the first.
  - An open governed request is **closed in the portal after 180 days** (new setting
    `GOVERNANCE_REQUEST_OPEN_DAYS`, `0` = never). Before, a request the console ended in a state
    the portal does not know stayed open here for ever and counted against the user's limit.
  - A `GOVERNANCE_TOKEN_FILE` that can't be read for a while no longer makes group pages fail:
    the last token read is used, and with none the directory's groups show as closed to requests.
- **Membership end dates**: a removal the directory did not answer for is tried again at the next
  hourly run. Before, it waited a day like a removal the directory refused.
- **Import**: an LDIF record with two values for a single-valued field is refused with a message
  (before: the first value was taken silently). An import that is cancelled, times out or fails
  is still audited as `data.imported`, with `stopped` and how many rows were tried. After 5 rows
  in a row the directory did not answer for, the import stops and the remaining rows are
  reported as not tried.
- **Sponsor renewals**: of two renewals of one entry at the same time, the second is answered
  409 (*changed*); before, the entry could end up with two end dates.
- **Attributes Active Directory returns in parts** (`;range=`, more than 1,500 values): saving a
  form that would replace such an attribute is answered 409 (`ranged_values`). Before, only
  member lists were protected, and any other such attribute was replaced by the part read.
- **Certificates**: a field named `userCertificate` finds and writes the value a directory holds
  as `userCertificate;binary`, and the other way round.
- **Sorted entry lists**: a directory that answers a sorted page with a general error (result
  codes 1, 2 or 80) is treated like one that refuses the sort: the portal sorts for a minute.
- **Shared database**:
  - `DSP_DATABASE_URL` must be a direct connection or a pooler in **session** mode. The instance
    that runs the single-instance work now checks that its session still holds the lock; behind
    a pooler in transaction mode it steps down, with an `ERROR` in the log that says so.
  - A schema migration that can't get its lock within 30 s **fails the start** (the instance is
    restarted and tries again) instead of waiting without limit, and so does one the database
    stops answering for 15 minutes.
  - A job marked seen through one instance no longer shows as new again on another.
- **Webhooks**: a webhook whose host no longer resolves can be switched off or deleted; the host
  is checked when a webhook is created, enabled or given another address.
- **License upload**: a failure part-way through the installation is audited and answered with a
  message that says the stored license may already be the new one. Before, a bare server error.
- **Audit**: the summary of repeated denials no longer carries the request id and session of the
  request that happened to write it. A search (file store) no longer shows an event whose write
  to disk has not finished.

### Upgrade notes: client limits, sign-in answers, filters, exports and request history

- **Sign-in while the directory has trouble** is answered 503 (`directory_unavailable`) and not
  counted towards the lockout: when the directory can't be reached, and when it answers the
  sign-in with an error of its own (operations error, protocol error, busy, unavailable, a time
  or administrative limit). A sign-in the directory refuses because of the account (locked,
  inactivated, password to be changed) gets the same 401 as a wrong password and counts.
- **Per-client limits count an IPv6 client by its /64 network**, in the web tier and in the API
  (sign-in, single sign-on, invalid API tokens). An IPv4 client that a proxy reports in its IPv6
  form (`::ffff:192.0.2.10`) counts as that IPv4 address.
- **Invalid API tokens over the limit are audited**: `access.denied` with the reason
  `api_token_rate_limited`, one event per network and minute with a count. They were not
  recorded before; a SIEM rule on `access.denied` will see them.
- **A filter that tests a password attribute is refused** when a directory, its group access or a
  drop-down is saved (by any name, option or OID of the attribute, with spaces around the name,
  or through a match on every attribute). A filter of that kind stored before the upgrade is
  **still used as it is**: the API names each one in its log at startup (a warning that starts
  with `Directory "<name>": its filter tests`), and the directory's settings can't be saved
  again until the filter is changed.
- **CSV exports** guard formula-like text inside a value too (after a `;`, a tab or a line
  break), not only at the start of a cell, and the import removes those apostrophes again, in
  the `dn` column as well. Re-importing a file an earlier release exported changes a value only
  if it holds `'` followed by `=`, `+`, `-` or `@` right after a `;`, a tab or a line break.
- **Request history**: requests their requester withdrew are counted apart from decisions (the
  newest 20 of each requester, 1,000 in all). Older withdrawn requests beyond that are dropped
  at the first change after the upgrade; the audit trail keeps every one. A request cancelled in
  the governance console counts as a decision.

### Upgrade notes: deployment defaults, packages and releases

No new required setting and no database migration. What an installation notices:

- **The API runs the G1 collector with 60% of its memory limit as heap** (image, chart and
  systemd unit; before: the collector the JVM picked, the serial one under about 1792Mi, with
  75%). Under the default 1536Mi limit the longest pause measured in a load test fell from
  435 ms to 22 ms. G1 needs more memory outside the heap, so the heap is smaller: the memory a
  chart may use is about a fifth less (58 MB a job instead of 72 MB at that limit), and exports
  ran slower in the same test. A `JAVA_OPTS` (Helm `api.javaOpts`) you set yourself is used as it
  is, as before: add `-XX:+UseG1GC` and lower `-XX:MaxRAMPercentage` there to get the same.
- **`/api/info` and every audit event report the release's version** (`1.2.3`). They said
  `0.1.0` in every release so far; a build that is not a release says `0.0.0-dev`. A SIEM rule or
  dashboard that matches the old constant needs the new value.
- **Docker and Podman package.** Container logs are bounded where the engine would keep them
  without limit (Docker's `json-file`: 50 MB in 5 files a container; Podman's `k8s-file`: 50 MB;
  `LOG_MAX_SIZE`, `LOG_MAX_FILES`, `LOG_ROTATION=off` in `.env`; another log driver is left as
  it is). Containers get time to finish requests when stopped (API 45 s, web 40 s).
  `./portal.sh backup` writes archives only the user who ran it can read, adds
  `<file>.license.tar.gz` with the license volume (the installation id a license is bound to),
  and takes `--stop` for a copy with the API stopped. `./upgrade.sh` now takes its backup that
  way, so the portal is down from the copy until the new version is healthy; if the upgrade ends
  in between, `.env` is put back and the running version is started again, unless the new API
  was already created (then it stays, and the script says how to go on or back). Images that
  come from a registry are fetched before the API is stopped. `./portal.sh restore` replaces
  the license volume only with `--with-license` or a yes typed on a terminal. A scheduled
  `./portal.sh backup` of a busy portal that failed now and then ("file changed as we read it")
  still fails, and now says to use `--stop`.
- **Native package.** `install.sh` writes the nginx site from `portal.env` on every run
  (`MAX_BODY_SIZE`, `ENS_CSP_REPORT_ONLY` and the two web-tier limits now take effect; they were
  offered in `portal.env` and ignored), and a change made by hand in the installed site is
  replaced (the old site is kept as `/etc/directory-services-portal/nginx-site.previous`, and a
  site that was changed by hand also as `nginx-site.edited-<time>`). The settings are checked
  before anything is stopped or replaced, and nginx is restarted when `NGINX_LISTEN` changes. When
  nginx refuses the new site, the previous one is put back and **`install.sh` ends with an
  error**, where it used to report success and leave a site nginx could not load. An option it
  does not know is refused, not ignored. On an upgrade, `--start` stops the API, archives its
  data to `/var/backups/directory-services-portal` (with the directories `portal.env` moves it
  to, and what a linked data directory points to) and keeps the previous jar next to the new one.
- **Helm chart.** A values key the chart does not know (a misspelling such as
  `networkPolicy.enable`, or a key from another chart version) now fails `helm install` and
  `helm upgrade` with *Additional property ... is not allowed*: run `helm template` with your
  values file before upgrading. As a dependency of another chart, the usual condition key
  (`directory-services-portal.enabled`) is accepted. `api.javaOpts` has the new default above. Readiness is always
  asked on the port that serves users. With more than one replica, pods are spread over nodes
  where possible, and the web tier gets a PodDisruptionBudget; with several API replicas run at
  least two web replicas (`web.replicaCount`), since every request passes through the web tier.
  nginx's temporary files are limited to 1Gi a pod (`web.tmpSizeLimit`). The restart annotations
  for a chart-generated proxy secret or secrets key describe the value that is stored from the
  first install on, so the first upgrade after an install no longer restarts the pods for that
  reason alone.
- **Web tier.** Responses are compressed for clients that reach nginx through a proxy or load
  balancer speaking HTTP/1.0 or adding `Via` (they got them uncompressed, three to eleven times
  larger in our measurements), and a slow download buffers at most 8 MB on disk a request
  instead of up to 1 GB, nginx's default. An upload over `MAX_BODY_SIZE` to `/api` is refused
  with 413 in the API's error format (`{"error": …, "code": "too_large"}`) instead of nginx's
  HTML page, so the page shows why. The web image no longer serves the base image's sample
  files (`/poweredby.png`, `/404.html` and the like).
- **PostgreSQL.** The documented minimum is now version 15: the PostgreSQL project no longer
  supports 13 and 14. Nothing in the portal changed; it still runs on them.
- **Membership end dates with several API replicas.** One end is carried out by one replica
  even when a run of the job outlasts its 30-minute lock: before, two replicas could then both
  remove the member, and the end was audited and sent to webhooks twice.
- **Releases** (this repository's administrators): the images of a release tag are published
  under the version's tags only once the `release` job is approved, a version that is already
  released is not replaced, and two optional repository variables are new. See
  [Releases](#releases).

### Upgrade notes: webhook backlog, governance console, abandoned searches and editors

One optional setting is new: `WEBHOOK_MAX_AGE` (Helm `integrations.webhooks.maxAge`, default
`72h`). With the shared database there is one migration (V18): a small table for webhook holds
and an index on the delivery table. Building the index reads the whole delivery table (the
delivery log of the retention too, not only what waits), and writes to the table wait while it
does: instances of the previous release queue new deliveries when it is over. Measured on a
test database: 1.2 s for 2 million deliveries (1.6 GB) read from disk, 0.3 s from memory;
slower storage takes longer in proportion. What behaves differently:

- **A receiver that is down is held as a whole.** After a failed connection the webhook waits
  one retry step, counted from the end of the failed attempt (in file mode it was counted from
  its start); the deliveries behind it are not rewritten. Before, every waiting delivery of that
  webhook was given a new time at each failure, which on a large backlog took seconds and filled
  the database log. The delivery log shows the hold as the next attempt time, as before. "Send
  test event", a change of the URL and a new signing secret end the hold.
- **Deliveries expire.** One that has waited longer than `WEBHOOK_MAX_AGE` is failed with that
  reason, and `webhook.delivery-expired` is audited once per webhook and hourly pass. Set `0` to
  keep the old behaviour (no limit). The webhook stays enabled. A delivery an instance is
  sending at that moment is left for the next pass, so an answer on its way is not lost.
- **Disabling or deleting a webhook** with a large backlog answers after the first 5,000
  deliveries are failed; the rest follow right after, also while deliveries to other receivers
  are going out. In file mode the outbox limits are shared
  among the enabled webhooks, so one dead receiver cannot fill the outbox for the others.
- **Governance console**: reading an answer has a deadline (a console that sends headers and
  then stalls fails after 4 s instead of holding a request); lookups for a group list wait their
  turn among 16 at a time within 1.5 s, so a list of 100 groups shows all their governance states
  when the console is quick, not only the first 16; "My requests" asks for the states of all the
  user's requests together and waits at most 1.5 s, showing the stored state for the rest.
- **Audit page**: a search the page has moved on from is ended on the server (the page sends
  `X-DSP-Search-Scope`; the replaced request is answered `409` `superseded`, which only that page
  sees). When both search places are taken the page asks again twice before it says so and offers
  **Try again**. API clients that send no such header are unaffected.
- **Charts being tried out**: when a chart in the explorer or the chart dialog is changed while
  its computation runs in the background, the replaced computation is cancelled and not
  announced (unless another tab of the browser is waiting for the same one). Leaving the
  explorer still lets it finish and notifies, as before. Dashboards and
  saved analyses are never cancelled this way.
- **Permissions and Data analysis without the form builder**: these pages now name the
  directories with a license that does not include `form-builder` (they read
  `GET /api/admin/definition-names`: id, name, slug, icon, directory, base DN, mode and whether
  everyone can read; administrators only). Before, the Permissions page said "No directory
  definitions" and a new analysis never finished loading.
- **Editors**: the analysis editor and the dashboard editor show and save the item the address
  names (after following a notification from one item to another they kept the first item's
  settings under the second's title, and Save put them over the second). In the chart editor
  the filter keeps the spaces typed into it and the number boxes take what is typed. Emptying a
  required setting of a directory-search drop-down no longer blanks the form editor. Warnings the
  server returns when a form is saved are shown. A pattern such as `[A-Za-z\s-']+` is now also
  checked in the browser (before, only when the entry was saved). When adding a grant with
  several LDAP directories, only people found in the directory now chosen are offered.
- During a rolling upgrade, instances of the previous release do not know holds: they try a
  held webhook's first delivery again at their next run. While both releases run, a receiver
  that is down is tried more often, and its oldest waiting deliveries use up their attempts
  (`WEBHOOK_MAX_ATTEMPTS`) up to twice as fast; one that runs out is failed for good. Keep
  that window short. After a rollback the new table and index are unused and harmless. A hold
  is kept in memory in file mode and ends with a restart.

### Upgrade notes: unanswered writes, incomplete results, audit outputs and background tasks

Nothing needs changing. What behaves differently:

- **A directory write with no answer is no longer sent again blindly.** When a change gets no
  answer (a time-out, a connection dropped mid-request), the portal reads the entry to see
  whether it was made. If it was, the request succeeds as usual. If it was not and the
  connection was found dead before anything could have arrived, it is sent once more. Otherwise
  the request fails with `503` and a message to look at the entry first, and its audit event has
  `details.outcome` `unconfirmed`. Before, the change was sent a second time and the refusal of
  the second ("already exists", "no such attribute value") was reported although the change had
  been made.
- **Audit exports that were cut short say so.** An export that stopped at its 100,000 events, at
  `ENS_AUDIT_QUERY_MAX_SCAN` or at the search time limit is still delivered, but its file name
  ends in `-partial`, the response has `X-Audit-Truncated: true`, the `audit.exported` event has
  `details.truncated` and the severity `warning`, and the page keeps a warning on screen.
- **Comparisons count what they could not check.** When a source is larger than
  `METRICS_MAX_ENTRIES`, keys that were not found in it are reported as "not checked" (CSV cell
  `not checked`, summary field `unchecked`), no longer as missing. The limit now counts entries,
  so a source of exactly the limit is not marked as cut.
- **Background tasks**: an analysis stops after `JOBS_ANALYSIS_TIMEOUT_MINUTES` (new, default 60;
  imports have no limit); a quality check's pattern stops being tried after
  `ANALYSIS_PATTERN_SECONDS` (new, default 10) of matching in one run, and the result says on how
  many entries it was not checked; deleting an analysis cancels its runs; stored results whose
  analysis no longer exists are removed at startup once they are an hour old. A chart answered
  within its request is kept only as long as it can be reused, so quick requests no longer push
  other users' finished results out of the list. A chart result computed with administrator
  rights is refused (403, run it again) once the user is no longer an administrator.
- **Audit outputs**: sending to Splunk HEC has a deadline for the whole request (twice the
  time-out), not only for each read; a token containing white space is not used (the output
  reports the error, without the token). The
  delivery status shows, for stdout and the file, how many lines wait and how many were dropped,
  and readiness details name dropped lines (the server stays ready: the events are stored).
  **Verify integrity** reports a stored line without its chain field as broken, and no longer
  fails when retention deletes events during the check. In file mode, when a failed write could
  not be cut off the file again, audited requests are refused until it can. A send that ends
  because the output is stopped (shutdown, or another instance took over delivering) is no longer
  shown as a failed delivery.
- During a rolling upgrade, instances of the previous release do not cancel a deleted analysis's
  run and may store its result; the upgraded instances remove it at their next start (unless no
  analysis is defined at all: then nothing is removed, because an empty list is also what a
  configuration that did not load looks like). An instance of the previous release shows a key
  that was not checked as "not present" and exports it as `no`, as before. A chart result it
  marks as seen or expired loses the note that it was computed with administrator rights, so
  that result is not refused later; this ends with the result, after `JOBS_RETAIN_MINUTES` at most.

### Upgrade notes: who the API believes, self service, group access and tokens

- **A proxy of your own in front of the API** (not the portal's web tier) must now either send
  the proxy secret (`X-DSP-Proxy-Secret`) or be listed in `API_TRUSTED_PROXIES` (Helm
  `api.trustedProxies`); otherwise its `X-Forwarded-*` headers are ignored and the API logs a
  warning naming the address. The release packages and the Helm chart set this up for the
  portal's own web tier. During a Helm rolling upgrade, web pods of the previous release don't
  send the secret yet: for those minutes the API sees their requests as coming from the web
  pod's address (sign-in limits count per web pod, audit events name it). A chart rendered with
  `helm template` or by a GitOps tool gets no generated secret: set
  `x509.proxySecret.existingSecret`. The demo `docker-compose.yml` in the source tree sets no
  secret, so the API warns there
  ([Security headers and cookies](#security-headers-and-cookies)).
- **Helm: the metrics port left the API Service.** Prometheus scrapes the new headless Service
  `<release>-directory-services-portal-api-metrics`; the chart's ServiceMonitor already points
  at it. A scrape configuration of your own that named the API Service's `management` port needs
  the new name. While the NetworkPolicy is off (the default), the install notes say which pods
  can reach the API.
- **Self service by an attribute may now be refused.** Where people with a write grant on a
  definition (a help desk, say) can change the attribute another definition finds a user's own
  entry by, one of them could make someone else's entry count as their own. Such a definition no
  longer matches anyone: its page in *My profile* is gone until an administrator matches by the
  DN or `entryUUID`, or makes the field read-only in the form those people write with. The API
  logs each affected definition at startup (`Self service in "…" is REFUSED: …`), and the form
  editor warns. `SELF_MATCH_TRUST_WRITERS=true` keeps the previous behaviour for an installation
  that trusts everyone with such a grant ([End users](#end-users)).
- **A group nested in an administrators' group is guarded like one.** Owners who are not
  administrators can no longer add members or owners to it, approve its requests or change its
  end dates (403), and it is never open to join. Nesting is followed up to five levels.
  `PROTECTED_GROUPS` names further groups to guard ([Group access](#group-access)).
- **Time-limited memberships follow a renamed member.** With the shared database, migration V17
  adds a column to `dsp_group_membership_expiry` (the member's `entryUUID`, `nsUniqueId` or
  `objectGUID`); it is filled in by the hourly run. A release before this one neither reads nor
  writes it, so a rolling upgrade and a rollback are safe. An end date that is dropped because
  the member left the group another way is now audited.
- **A server that loses the database stops accepting API tokens after 5 minutes.** With several
  API instances, one that cannot check the shared database answers requests that carry a valid
  API token or audit pull token with `503` (`code` `store_unavailable`, `Retry-After: 30`) once
  its copy of the tokens is older than `DSP_TOKEN_OUTAGE_LIMIT` (default `5m`), instead of
  accepting them for as long as the outage lasts. Integrations should retry on 503. `0` keeps
  the previous behaviour; a limit under one minute is raised to one minute
  ([High availability](#high-availability-several-api-instances)).
- **Sign out says when it failed.** If the request does not reach the API, the browser stays
  signed in and shows "You are still signed in" with *Try again*, instead of the sign-in page
  over a session that still works.

### Upgrade notes: sign-in, web tier and deployment fixes

- **Client addresses behind a proxy in front of the web tier**: new `WEB_TRUSTED_PROXIES` (Helm
  `web.trustedProxies`), the addresses or CIDRs of an ingress controller, load balancer or TLS
  proxy whose `X-Forwarded-For` the web tier may believe. Unset, as on an upgrade, everyone behind
  such a proxy still has its address; while single sign-on is on the API warns at startup. The
  single sign-on start limit's default rises from 30 to 600 a minute per address, so one shared
  address no longer turns users away at a morning peak; a release-package `.env` or `portal.env`
  that sets `SSO_START_LIMIT_PER_MINUTE=30` keeps it: raise it, or set `WEB_TRUSTED_PROXIES`
  ([Security headers and cookies](#security-headers-and-cookies)).
- **Release package backups**: `./portal.sh backup` writes `<file>.part` and renames it when
  complete, so a failed backup leaves no truncated archive. `./portal.sh restore` checks the
  archive before stopping the API and extracts it next to the data before replacing it; on a
  failure the data is left as it was and the API started again. With `DSP_DATABASE_URL`,
  `upgrade.sh` warns that the database is not in its backup (and asks before going on when run
  from a terminal).
- **SAML metadata is read again** every `SSO_SAML_METADATA_REFRESH` (default `1h`; Helm
  `sso.saml.metadataRefresh`), and at once when a response's signature fails, so an IdP's new
  signing certificate is used without restarting the API. Nothing to configure.

### Upgrade notes: multiple directories and failover

Nothing changes on upgrade: the `LDAP_*` settings still describe one directory, now called
`default`. New and optional:

- **Failover**: `LDAP_URL` may list several servers of one directory, separated by commas or spaces
  (`ldaps://dc1.example.com:636,ldaps://dc2.example.com:636`); they are tried in order
  (`LDAP_SERVER_SELECTION=round-robin` takes them in turn). Not a licensed feature.
- **Several directories** (`PORTAL_DIRECTORIES_<n>_*`, the license feature `multi-directory`), see
  [Multiple directories](#multiple-directories). Without that feature only the first is used.
- At its first start the API upgrades the stored configuration (`portal-config.json` in `DATA_DIR`,
  or the shared database's copy) to version 2: every definition and grant gets
  `"directory": "default"`. Keep a backup of `DATA_DIR` (or the database) before upgrading if you
  might go back to an earlier release: it ignores the new field, but don't run both at once.
- Additive fields: `directory` on definitions, grants, the signed-in user (`/api/auth/me`), the
  integration API's directories and every webhook payload; `details.directory` and
  `details.actorDirectory` in audit records; a `directory` tag on the `ens_dsp_ldap_*` metrics.
  The readiness health check's `ldap` component lists each directory (`details.directories`) once
  there are several. New administrator page: *Administration > LDAP directories*.

### Upgrade notes: license menu entry

Nothing changes on upgrade. New and optional: `ENS_LICENSE_MENU_VISIBLE` (default `true`; Helm
`license.menuVisible`) - `false` hides the license page's entry in the navigation menu
(*Administration > License*) while the page and every way to it while a license is missing,
expiring or read-only stay ([Licensing](#licensing)). `GET /api/license` gains the field
`menuVisible`. The release bundle's `env.template` and the native `portal.env` list it, commented
out; `upgrade.sh` keeps your `.env`, so add it only if you want the entry hidden.

### Upgrade notes: single sign-on and the shared database

Upgrading an existing installation needs no change: without `SSO_*` and `DSP_DATABASE_*` the
portal signs in, stores its data and runs as one instance exactly as before (the Helm chart keeps
one replica and the `Recreate` strategy). What is new and optional:

- [Single sign-on](#single-sign-on-openid-connect-saml-20) (OIDC, SAML 2.0), off until configured.
  The login page gets a button per provider; `/api/auth/sso/**` is new (the web tier already
  forwards `/api/`).
- [The shared database](#high-availability-several-api-instances) (`DSP_DATABASE_*`, PostgreSQL)
  for several API instances. Its first start imports `DATA_DIR`; keep the data volume mounted for
  it, and don't return to running without the database afterwards.
- License state in the database: with `DSP_DATABASE_*` the installation id, license and
  revisions move into the database at the first start (imported from the license volume, so keep
  it mounted then); an upgraded database with no id to import refuses to start rather than make a
  new one, as does a pod running without the license volume while the database has no id
  (`ENS_LICENSE_ALLOW_NEW_INSTALLATION_ID=true` overrides only while the database holds no license
  state). Without the database the license files are used exactly as before.
- Helm: the license PVC now carries `helm.sh/resource-policy: keep`, so `helm uninstall` no
  longer deletes it; delete it with `kubectl delete pvc` when you mean to.
- Helm: `api.replicaCount` may exceed 1 (with the database),
  `api.updateStrategy`, `api.podDisruptionBudget`, `database.*`, `sso.*`,
  `networkPolicy.egress.database` and `.sso`.
- The release bundle's `env.template` lists the new variables; `upgrade.sh` keeps your `.env`, so
  add them from the template only if you use them. The native package reads the same variables
  from `portal.env`.

### Upgrade notes: readiness review fixes (October 2026)

What changes for an upgraded installation, and what to do (nothing, unless a line says so):

- **`DIRECTORY_MODE=memory` (the built-in demo directory) needs `DEMO_MODE=true`**, or an API that
  listens on loopback only (`SERVER_ADDRESS=127.0.0.1`, as the native package does); otherwise it
  refuses to start (ERROR in the log). The release package's `install.sh` (also run by
  `upgrade.sh`) adds `DEMO_MODE=true` to an `.env` that sets `DIRECTORY_MODE=memory` and has no
  `DEMO_MODE` line; the Helm chart sets it when `directory.mode` is `memory`;
  `docker-compose.demo.yml` sets it. A bare jar or image run with the default mode must now set
  `DIRECTORY_MODE=ldap` (a real directory) or `DEMO_MODE=true`. New in `env.template`:
  `DEMO_MODE=false`.
- **The release package publishes plain HTTP on this host only by default.** A new `.env` written
  by `./install.sh` without `--bind` has `WEB_BIND=127.0.0.1` (with `--https`, `0.0.0.0` and
  `ENS_COOKIE_SECURE=true`, as before); `--bind 0.0.0.0` publishes plain HTTP on every interface.
  An existing `.env` is never rewritten: `upgrade.sh` keeps its `WEB_BIND` (none: every interface)
  and `install.sh` warns when plain HTTP is published beyond the host or `ENS_COOKIE_SECURE` is not
  `true`. The native package's nginx site now listens on `NGINX_LISTEN` from `portal.env`: new
  installs `127.0.0.1:8080`; an upgraded `portal.env` without it keeps `8080` (every interface).
- Single sign-on starts are limited per client address: `SSO_START_LIMIT_PER_MINUTE` (default
  `30`, per replica); in-memory sign-in requests are capped at `SSO_MAX_PENDING_REQUESTS` (default
  `10000`), and expired ones are removed every minute (was five). A refused start lands on the
  login page with "wait a minute".
- A startup WARN when the API is evidently behind a proxy (`X509_SOURCE=header`, or a loopback
  `SERVER_ADDRESS`) while `SERVER_FORWARD_HEADERS_STRATEGY` is `none`: the per-address limits
  then see only the proxy's address. Set it to `framework` (every package and the chart do).
- A startup WARN when `SSO_OIDC_USERNAME_CLAIM` is a claim the provider lets be changed
  (`preferred_username`, the API's default, `email`, `upn`, ...). Sign-in is unchanged; move to
  `sub` or Entra ID's `oid` when you can ([how](#single-sign-on-openid-connect-saml-20)). New
  release-package `.env` files get `SSO_OIDC_USERNAME_CLAIM=sub`; the Helm chart's default stays
  `preferred_username`, because chart defaults apply to upgraded releases too: set it yourself.
- Self service matching by an attribute (a definition's *self match*, other than by DN) is now
  refused, with a message on *My profile*, while users can edit either attribute in self service,
  and when the user's value matches more than one entry (matching by the user's `dn` may still find
  several, e.g. devices). Check definitions that match by `mail` or similar: make the field not
  self-editable, or match on an attribute users can't change. The form linter warns about it.
- Webhooks: when the shared database is unreachable as an entry changes, its events are kept in
  memory and queued once it is back, instead of being logged and lost. Nothing to configure.

### Upgrade notes: readiness review round 2 (October 2026)

An upgraded installation keeps working with no change; new installations get the safer settings.

- **Webhook signing secrets can be stored encrypted**: `DSP_SECRETS_KEY` (or
  `DSP_SECRETS_KEY_FILE`; 32 random bytes in base64, `openssl rand -base64 32`). Unset, as on an
  upgrade, they are stored as before, with a WARN at every start; set it and they are encrypted at
  the next start ([Webhooks](#webhooks)). Who gets one: a new `.env` written by the release
  package's `install.sh` (`--force-env` keeps the previous `.env`'s key; an existing `.env` is never
  given one, `install.sh` only says so); a new native install (`/etc/directory-services-portal/secrets-key`,
  `DSP_SECRETS_KEY_FILE` in the new `portal.env`); a new Helm release that can see the cluster
  (`integrations.webhooks.secretsKey.generate`, default `true`: a random key in the chart's Secret
  under `secrets-key`, kept by upgrades; never generated by an upgrade or by `helm template`/Argo
  CD - set `integrations.webhooks.secretsKey.value` or `.existingSecret` there). **Keep a copy of
  the key with, but apart from, your backups**; every replica needs the same key, and the API
  refuses to start if the stored secrets were encrypted with another key or none is set.
- **Webhooks with the shared database**: an entry change's deliveries are now written in the
  transaction of its audit event (nothing to configure).
- **Per-address limits across replicas**: with the shared database, failed API tokens
  (`API_FAILED_TOKEN_LIMIT_PER_MINUTE`) and single sign-on starts (`SSO_START_LIMIT_PER_MINUTE`) are
  counted in the new table `dsp_rate_limit` (Flyway V4, applied at start), so the limits hold
  across replicas. Alone, nothing changes.
- **Signing out at the identity provider**: `SSO_OIDC_PROVIDER_LOGOUT` and `SSO_SAML_SINGLE_LOGOUT`
  (default `false`: an upgrade signs out as before, with a startup WARN while OIDC is on and its
  setting is `false`). New release-package `.env` files and new Helm releases (`sso.oidc.providerLogout`,
  `sso.saml.singleLogout`, empty: `true` on install, kept as they were on upgrade) turn them on. For
  OIDC register `https://<portal>/login?signed_out` as a post-logout redirect URI at the provider
  (not for providers that require `id_token_hint`, such as Okta: set it `false`). SAML single logout
  needs the SP signing key and certificate (`SSO_SAML_SIGNING_KEY_FILE`/`_CERT_FILE`, now listed in
  `env.template`; Helm `sso.saml.signing.existingSecret`) and an IdP offering it by HTTP-Redirect;
  this SP's metadata then lists `/api/auth/sso/saml/logout`, so give the IdP the metadata again.
  `POST /api/auth/logout` may answer a `redirect` the web client follows
  ([Signing out](#single-sign-on-openid-connect-saml-20)).
- **Releases** (this repository's administrators): signing and the upload run in a `release` job in
  the GitHub environment `release`, and the upload prefers an IAM role (`AWS_RELEASE_ROLE_ARN`)
  over the access-key secrets, which keep working, with a warning, until it is set. See
  [Releases](#releases) for what to create.
- **A deleted entry's audit record keeps every attribute it held**, not only those on its form
  (secrets `[redacted]`), and its `entry.changed` webhook names them all. Nothing to configure.

### Upgrade notes: integration API, webhooks, import and export, accessibility

Nothing needs changing: no API token or webhook exists until an administrator creates one, and
every new setting has a safe default. What is new:

- [The integration API](#integration-api-apiv1) (`/api/v1`, API tokens) and its OpenAPI document
  (`/api/v1/openapi`). The web tier already forwards `/api/`. Tokens are stored as SHA-256 in
  `DATA_DIR/api-tokens.json`, or in the shared database.
- [Webhooks](#webhooks): HTTPS only, and never to private, loopback, link-local or metadata
  addresses unless the host is in `WEBHOOK_ALLOWED_HOSTS`. Alone, they are kept in
  `DATA_DIR/webhooks.json` and `webhook-deliveries.json` (both owner-readable only: the first holds
  the signing secrets, so back up and protect `DATA_DIR` as before); with the shared database, in
  the database (new table `dsp_webhook_delivery`, Flyway migration V3, applied at start). A
  NetworkPolicy or firewall must let the API reach the receivers on 443 (the chart's
  `networkPolicy.egress.webhooks`).
- [Import and export](#import-and-export) on directory pages. The web tier's upload limit is now
  `MAX_BODY_SIZE` (default `5m`, as before); raise it together with `IMPORT_MAX_BYTES`. The native
  package's nginx site keeps `client_max_body_size 5m`; edit it there.
- [Accessibility](#accessibility): darker secondary text, underlined links in text, 3:1 form-field
  borders, a skip link and a title per page.
- The release bundle's `env.template` lists the new variables (`API_*`, `WEBHOOK*`, `EXPORT_*`,
  `IMPORT_*`, `BULK_MAX_MEMBERS`, `MAX_BODY_SIZE`); `upgrade.sh` keeps your `.env`.

### Upgrade notes: group access enhancements

Nothing needs changing: every new [Group access](#group-access) setting is off or empty until an
administrator sets it, and stored definitions and requests are read as before. What is new:

- Per definition: owners may change a group's owners, requests expire after a number of days,
  open groups are joined without approval, and memberships can have an end date (with an
  optional longest membership).
- For owners on a group's page: adding people from a pasted list, exporting the members as CSV,
  and the group's past requests. In *To review*, several requests are decided at once.
- With the shared database, the first start creates `dsp_group_membership_expiry` (Flyway
  migration V13). Alone, end dates are kept in `DATA_DIR/group-membership-expiries.json`.
- New audit actions: `group.access-expired`, `group.membership-end-date` and
  `group.membership-expired`; new `details.via` values on `entry.update`: `group-owners`,
  `group-join` and `group-membership-expired` (by the system).
- The demo directory has a sixth group, *social-club* (open to join).
- Owners of an organizational unit create and delete the groups directly in it, once a
  definition names the attribute that lists a unit's owners (empty until then: off). Both are
  the usual `entry.create` and `entry.delete`, with the new `details.via` value
  `group-container-owner`. In the demo Carol Chen owns `ou=groups` (by `seeAlso`).

## Releases

Cut a release by pushing a tag: `git tag v1.2.3 && git push origin v1.2.3`. The CI `image` job
then builds and tests the images (the API jar is stamped with the version, which `/api/info`
reports and the smoke test checks), packages the Helm chart
(`deploy/helm/directory-services-portal`, version and appVersion set to the release) and builds
the customer bundle from exactly those images with
`scripts/release-bundle.sh --chart <chart.tgz> <version> <api-image> <web-image>` (runnable
locally too). It pushes the images under a candidate tag only
(`candidate-<version>-<run>-<attempt>`), which no package or chart refers to. The `release` job,
once approved, gives those same images, by digest, the tags customers pull
(`ghcr.io/winllc/directory-services-portal-api|web:1.2.3`, and `1.2` unless the version has a
`-suffix`), and pushes the chart to `oci://ghcr.io/winllc/charts`:

| File | |
|---|---|
| `directory-services-portal-<version>.tar.gz` | the docker deployment package: images, compose files, `env.template`, `install.sh`, `upgrade.sh`, `portal.sh`, `license/` (a drop-in for the customer's license; never contains one) |
| `directory-services-portal-<version>-native.tar.gz` | the native (systemd) package, with the API jar and web client taken from the same images |
| `directory-services-portal-<version>.tgz` | the Helm chart (also pushed to `oci://ghcr.io/winllc/charts/directory-services-portal`) |
| `sbom-directory-services-portal-api.spdx.json`, `sbom-...-web.spdx.json` | SPDX SBOMs of the images (syft) |
| `SHA256SUMS` | checksums of the files above |
| `SHA256SUMS.asc` | GPG detached signature of `SHA256SUMS` (when a signing key is configured; `RELEASE_REQUIRE_GPG` makes it mandatory) |

**Releases are delivered from the S3 bucket**, not from GitHub Releases: nothing is attached to a
GitHub Release, whose own "Source code" archives are not an installable package. On a release tag the
`image` job first checks that `RELEASE_S3_BUCKET` and the AWS role (or, until it exists, the access
keys) below are set, and fails before anything is built or published if they aren't. It builds
and tests the images, pushes them as candidates and builds the bundle; the **`release` job** then,
in the GitHub environment `release`, checks that the version is not released already, tags the
images (`<version>` and, unless it is a pre-release, `<major>.<minor>` and `latest`), pushes the chart, signs the images and chart (cosign, by digest), checks those signatures
the way a customer would, signs `SHA256SUMS` (GPG) and uploads the bundle with short-lived
credentials from an IAM role assumed through GitHub OIDC. Only that job gets `id-token: write`,
and only on a release tag: pull requests never reach it (they rehearse the tagging against a
registry on the runner). Customers get the files from the bucket, for example through a presigned
link (`aws s3 presign`, valid for up to 7 days) or a download site in front of it.

**A released version is one set of files.** Building a tag again (all jobs re-run, or the tag
moved and pushed again) makes other images and another bundle, and the `release` job refuses to
put them in place of what customers may already have: it compares the registry's `<version>` tags
with the digests it was handed, and the bucket's `SHA256SUMS` with its own. Re-running the
`release` job alone after a failure further on is the same build and goes through. To replace a
release on purpose, set the repository variable `RELEASE_ALLOW_REPLACE` to exactly that version
for the run, and remove it afterwards; the run says so in a warning. The better fix for a bad
release is a new version.

**Who can release.** A release starts from any `v*` tag anyone with write access pushes, and is
published when the `release` environment lets its job run. Nothing in this repository restricts
either, so set both up in GitHub (Settings): a tag ruleset for `v*` that limits who may create,
move or delete those tags, and required reviewers on the `release` environment (step 3 below).
Until reviewers are set, the candidate images of every tag are tagged and uploaded without
anyone approving.

The files are uploaded to `s3://<bucket>/directory-services-portal/<version>/`, and for versions
without a `-suffix` `directory-services-portal/latest.txt` is set to the version. They are also
kept as the workflow artifact `release-directory-services-portal-<version>` (30 days; the
signature as `...-signature`). Every
pull request does a dry run (version `0.0.0-pr<number>`, artifact kept 3 days, never
uploaded; the chart is packaged but not pushed). The `helm` job lints the chart and validates
its output with kubeconform on every pull request and push to `main`, for each values file in its `ci/` directory. GPG signing is skipped, with a note in the job summary, until a key is configured;
a release tag needs the bucket and its credentials (Settings > Secrets and variables > Actions, and
Settings > Environments):

| | Name | Where | |
|---|---|---|---|
| variable | `RELEASE_S3_BUCKET` | repository | bucket name |
| variable | `AWS_RELEASE_ROLE_ARN` | repository | the IAM role the `release` job assumes (below) |
| variable | `RELEASE_S3_REGION` | repository | region (default `us-east-1`; `auto` for R2) |
| variable | `RELEASE_S3_ENDPOINT` | repository | S3 endpoint URL for Cloudflare R2 / MinIO (empty for AWS) |
| secret | `RELEASE_GPG_PRIVATE_KEY` | environment `release` | ASCII-armored private signing key |
| secret | `RELEASE_GPG_PASSPHRASE` | environment `release` | its passphrase (if any) |
| variable | `RELEASE_REQUIRE_GPG` | repository | `true`: a release without the signing key fails before anything is tagged or uploaded. Set it once the key exists; unset, a missing key is a warning and `SHA256SUMS.asc` is not made |
| variable | `RELEASE_ALLOW_REPLACE` | repository | normally unset; a version, to let that one release be replaced (above) |
| secret | `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` | repository | **fallback only**, while `AWS_RELEASE_ROLE_ARN` is unset (R2 and MinIO, which have no IAM roles, keep using them); both jobs warn |

The variables stay at repository level because the `image` job checks them before anything is
built, and environment settings are only visible to the job in that environment. What an
administrator sets up once:

1. **The IAM OIDC provider** (once per AWS account): IAM > Identity providers > Add provider,
   OpenID Connect, URL `https://token.actions.githubusercontent.com`, audience `sts.amazonaws.com`.
2. **The role**, with a trust policy limited to this repository's `release` environment, and a
   permission policy limited to the release prefix:

   ```json
   {"Version": "2012-10-17", "Statement": [{
     "Effect": "Allow",
     "Principal": {"Federated": "arn:aws:iam::<account>:oidc-provider/token.actions.githubusercontent.com"},
     "Action": "sts:AssumeRoleWithWebIdentity",
     "Condition": {
       "StringEquals": {
         "token.actions.githubusercontent.com:aud": "sts.amazonaws.com",
         "token.actions.githubusercontent.com:sub": "repo:winllc/directory-services-portal:environment:release"
       }
     }
   }]}
   ```

   ```json
   {"Version": "2012-10-17", "Statement": [
     {"Effect": "Allow", "Action": ["s3:PutObject", "s3:GetObject"], "Resource": "arn:aws:s3:::<bucket>/directory-services-portal/*"},
     {"Effect": "Allow", "Action": ["s3:ListBucket"], "Resource": "arn:aws:s3:::<bucket>",
      "Condition": {"StringLike": {"s3:prefix": "directory-services-portal/*"}}}
   ]}
   ```

   `s3:GetObject` and `s3:ListBucket` are for the check that a version is not uploaded already
   (with `ListBucket`, S3 answers "not found" for a new version instead of "forbidden"). A role
   that may only write still releases: the job warns that it could not ask the bucket, and relies
   on the registry's tags.

   A job in an environment gets `sub` = `repo:<owner>/<repo>:environment:<name>`, so the role can
   be assumed by the `release` environment of this repository only; step 3 limits that
   environment to release tags. (For a `sub` that also names the tag, set the repository's OIDC
   subject template to include `ref` - `gh api -X PUT repos/winllc/directory-services-portal/actions/oidc/customization/sub -f 'include_claim_keys[]=repo' -f 'include_claim_keys[]=context' -f 'include_claim_keys[]=ref'`
   - and match `repo:winllc/directory-services-portal:environment:release:ref:refs/tags/v*` with
   `StringLike`.)
3. **The environment**: Settings > Environments > New environment `release`. *Deployment branches
   and tags*: selected tags only, rule `v*` (so no branch or pull request can use it). *Required
   reviewers*: the people who approve a release (each tag's `release` job then waits for one of
   them). Move `RELEASE_GPG_PRIVATE_KEY` and `RELEASE_GPG_PASSPHRASE` into the environment's
   secrets (delete the repository ones).
4. **The variable** `AWS_RELEASE_ROLE_ARN` = the role's ARN. Cut a release (or re-run the last
   tag's `release` job); its summary says *AWS credentials: role ...*. Then delete the
   `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` secrets and the IAM user's keys.

**Supply chain** (`.github/`): Dependabot proposes weekly updates (Maven, npm, the Dockerfiles'
base images, GitHub Actions; minor and patch versions grouped). Actions are pinned to commit SHAs
and base images to digests. Every pull request and push to `main` runs CodeQL (Java and TypeScript,
also weekly), fails on `npm audit --omit=dev --audit-level=high`, and scans both images and the
API jar's Java libraries with Trivy (`--severity HIGH,CRITICAL --ignore-unfixed`; accepted risks,
with their reason and a review date, go in `.trivyignore`). The library scan and the npm audit
also run every Monday (`.github/workflows/dependencies.yml`), so an advisory against a library
that hasn't changed fails a run without waiting for the next pull request; GitHub e-mails a failed
scheduled run to whoever last changed that workflow's schedule line. Advisories against
development-only npm packages (the test and build tools, which are not in what ships) do not fail
a build; the Monday run lists them in its summary and warns on high and critical ones. The build's
own inputs are pinned as well: the Maven wrapper checks the SHA-256 of the Maven it downloads
(`backend/.mvn/wrapper/maven-wrapper.properties`), and the one repository besides Maven Central
(Shibboleth's, for OpenSAML) is asked after Central and only for the `org.opensaml` and
`net.shibboleth` groups (`backend/.mvn/repository-filters/`), so it cannot supply any other
library. On a release tag, both images (by digest) and the chart are signed with
cosign (keyless, GitHub OIDC), and each image gets its SPDX SBOM as an attestation. Verify an image
with:

```bash
cosign verify ghcr.io/winllc/directory-services-portal-api@<digest> \
  --certificate-identity-regexp '^https://github\.com/winllc/directory-services-portal/\.github/workflows/ci\.yml@refs/tags/v[0-9]' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com
cosign verify-attestation --type spdxjson ghcr.io/winllc/directory-services-portal-api@<digest> \
  --certificate-identity-regexp '^https://github\.com/winllc/directory-services-portal/\.github/workflows/ci\.yml@refs/tags/v[0-9]' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com
```

(and the same for `-web` and `ghcr.io/winllc/charts/directory-services-portal@<digest>`). The
identity names the release workflow at a release tag: a looser pattern (any workflow of this
repository) would also accept something signed from a branch. The `release` job runs these checks
itself after signing and reports the result in its summary.

A customer verifies a download (with the ENS release signing key imported) before unpacking:

```bash
gpg --verify SHA256SUMS.asc SHA256SUMS
sha256sum -c SHA256SUMS          # add --ignore-missing if only the tarball was downloaded
tar xzf directory-services-portal-<version>.tar.gz && cd directory-services-portal-<version>
./install.sh                     # first install; upgrades: ./upgrade.sh ../directory-services-portal-<old>
```

## Licensing

The portal is proprietary to ENS Solutions (`LicenseRef-ENS-Commercial`, see [LICENSE](LICENSE));
using it requires a license.

The portal runs under a license file issued by the **ENS licensing portal** (format
`ens-license/1`, product id `directory-portal`) and checked offline against the ENS public keys
built into the API (`backend/src/main/java/com/winllc/dsp/license/EnsKeys.java`; never
configurable): the Ed25519 key `dabdc531a28916c5` and, from this release, the ECDSA P-256 key
`e0a2e4ff9c4f5bfc` (see [License verification under FIPS](#license-verification-under-fips)). The
verifier is the ENS library `ens-license` 1.2.0 in `com.enssolutions.license`, copied unchanged
from the products-page repository (`licensing/java`); the API keeps the license on its local
volume as before. For a trial or the demo, download an
evaluation license from your account on the ENS portal.

**Modes** (from the license's state):

| Mode | When | What works |
|---|---|---|
| unlicensed | no license, or one that is invalid, for another product, bound to another installation, superseded by a newer revision or not yet valid | sign-in/out, `/api/info`, `/api/health`, the license endpoints and the [audit log](#audit-logging) (`/api/admin/audit/**`, `/admin/audit`, `/api/audit/events`). Every other API call answers `403 {"error": "<why>", "code": "license_required", "state": "MISSING"}`; the web client takes administrators to the license screen and shows everyone else a "not licensed, ask your administrator" page |
| read-only | expired past its grace period, or a perpetual license whose maintenance ended before this release was built | `GET`/`HEAD`/`OPTIONS` (browsing, search, metrics) and the directory and group-member exports; anything else answers `403` with `"code": "license_read_only"`, except sign-in/out, the license upload and the audit log (verify, export, API tokens). A banner says so |
| full | valid, or expired within its grace period (administrators get a renewal reminder) | the features the license lists |

Evaluation licenses show a banner on every page. **Memory/demo mode** (`DIRECTORY_MODE=memory`,
`SEED_DEMO_CONFIG`; `docker-compose.demo.yml` runs it in containers, see
[Demo compose file](#demo-compose-file-embedded-demo-directory-no-ports)) needs a license too: an
unlicensed demo shows only the license screen.

**Features** (catalog ids; a license lists them as `directory-portal.<id>`; each is checked in
the API with `@RequiresFeature` or in code, and the web client hides what isn't enabled):

| Feature | What it gates |
|---|---|
| `directory-editor` | browsing, searching and editing entries: `/api/definitions/**`, `/api/directories/**`, the `/d/*` pages |
| `form-builder` | forms and directory definitions: `/api/admin/forms/**`, `/api/admin/definitions/**`, and the definition editor's DN browser and search preview (`/api/admin/browse`, `/api/admin/preview`); their admin pages |
| `self-service-profile` | *My profile*: `/api/me/**`, `/me` (and drop-down options for it) |
| `directory-editor` or `self-service-profile` | *Group access*: `/api/groups/**`, `/groups` (either feature unlocks it) |
| `white-pages` | read access for users who are not administrators: "everyone can read" directories, read grants and read-only (white pages) directories. Without it such users keep only directories they hold a write grant on; administrators keep everything |
| `smart-card-sign-in` | X.509 client-certificate sign-in (`/api/auth/x509`, certificate auto-login). When off, the login page doesn't offer it and the API refuses it with a message; password sign-in stays. With no license in effect at all it stays available, so an administrator can still reach the license screen |
| `metrics` | metrics, explorer and dashboards: `/api/metrics/**`, `/api/admin/dashboards/**`, `/metrics/*` |
| `data-analysis` | comparisons and quality checks, findings and CSV export: `/api/admin/analysis/**` |
| `schema-transfer` | schema import and export: `/api/admin/schema/import`, `/api/admin/schema/export` |
| `multi-directory` (enterprise) | more than one LDAP directory ([Multiple directories](#multiple-directories)). Without it only the first configured directory is used; the others are listed as disabled (*Administration > LDAP directories*, a WARN at startup), nobody signs in to them and their definitions answer `feature_not_licensed`. Several servers of one directory (failover) need no feature |

A feature the license leaves out answers `403` with `"code": "feature_not_licensed"` and
`"feature": "<id>"`. Core administration (schema, permissions, audit log, banners) needs only a
license in effect; the Permissions page and the data-analysis pages take the directories' names
from `GET /api/admin/definition-names` (administrators only), not from the form builder's list.
The size (`limit`, in directory users) is shown on the license screen but not
counted or enforced: counting directory users would mean scanning the whole directory.

**License screen** (*Administration > License*, `/admin/license`; `GET /api/license` and
`POST /api/admin/license`): state and message, licensee, edition, dates (expiry, grace,
maintenance), every feature ticked or not, the size, this **installation id** (copy it into the
ENS portal to bind a license to this installation) and an upload. The upload accepts the file as
the request body (`text/plain`) or as the multipart field `file`, and says why a file is refused
(not signed by ENS, another product, bound to another installation, an older revision, or not yet
valid or already expired while the installed license is in full effect: `"state": "NOT_IN_EFFECT"`).

**Clock**: so that setting the clock back doesn't bring an expired license back, the installation
records the latest time it has seen (hourly, in the state directory or the shared database) and
checks licenses as of a day before it whenever the clock is further behind. A clock that ran ahead
(an NTP fault, a VM restored with the wrong time, a mistaken `date -s`) therefore leaves licenses
checked as of that later time even after it is put right, and the license can read as expired or
read-only. With the shared database the time recorded is never more than an hour past the
**database's** clock, so one replica's clock running ahead no longer moves the others; only both
clocks ahead at once can (the replica whose clock is wrong checks its own licenses against it until
it is corrected, and logs a warning). When licenses are checked as of a later time, the license
screen says so (`details.clock` in `GET /api/license`, and the metric `ens_license_clock_behind`),
and an administrator can **reset the recorded time** once the clocks are right
(`POST /api/admin/license/clock-reset`, also while read-only): it becomes the clock's time (with
the shared database, the later of the server's and the database's clock; never before this
release's build date), and is audited as `license.clock-reset` with both times. Other replicas
follow within 30 seconds. The reset only lowers a time that is more than a day ahead of the clock
(`409 license_clock_not_ahead` otherwise); it gives an administrator nothing they couldn't do by
editing the state file or the `ens_license_installation` row.

**Files**: the license and the installation's state are environment settings, not Spring
properties:

| Variable | Default | Container image |
|---|---|---|
| `ENS_LICENSE_FILE` | `/etc/ens/directory-portal.lic` | `/var/lib/ens/directory-portal/license.lic` |
| `ENS_LICENSE_STATE_DIR` (installation id, highest revisions seen) | `/var/lib/ens/directory-portal` | `/var/lib/ens/directory-portal` |

**Menu entry and checks**: whether the navigation menu lists the license page, and how often
requests check the license. Spring properties (`ens.license-menu-visible`,
`ens.license-recheck`), unlike the two above:

| Variable | Default | Meaning |
|---|---|---|
| `ENS_LICENSE_MENU_VISIBLE` | `true` | `false` hides *Administration > License* from the navigation menu (the web client reads it from `GET /api/license`, field `menuVisible`). The page stays at `/admin/license` for administrators, and so do the ways to it: the license screen and its link in the reduced header while no license is in effect, and the links in the read-only and renewal notices. The license line at the bottom of the menu stays too. A value that is not a boolean stops the API at startup |
| `ENS_LICENSE_RECHECK` | `2s` | requests use the license as checked at most this long ago: one check at a time runs in the background (it reads the license file, or the shared database) while requests go on with the last answer. A license uploaded on this instance is in force at once; a file replaced by hand within this time; one uploaded on another instance (shared database) within this time plus up to 5 s, the interval at which the license store itself looks for another instance's changes. `0s`: every request checks (as before) |

The state directory, and the license file's directory, must be writable by the API (the upload
writes the file) and persistent: losing it gives the installation a new id, and bound licenses
must then be re-bound. `npm run dev` / `npm start` use `backend/data/ens-license`. The image
declares `VOLUME /var/lib/ens` (owned by the runtime user, group 0 writable for OpenShift); the
compose files mount the named volume `ens-license` at `/var/lib/ens/directory-portal`. The API
logs `License: ...` with the state and installation id at startup.

In the release package the license lives in the `ens-license` volume, or in the database with
`DSP_DATABASE_URL`; install it with `./portal.sh license <file>` (which sets `ENS_LICENSE` in `.env`)
or on the license screen. With the Helm chart it is on the license PVC or in the database
(`persistence.license`; `license.existingSecret` / `license.file` are passed as `ENS_LICENSE`).
With the database the license volume is read only on the first start, so a file copied into it
afterwards is not read: use `ENS_LICENSE` or the license screen.

The perpetual-maintenance check uses the build time from Spring Boot's build-info
(`spring-boot-maven-plugin` `build-info` goal) as the release date. Tests trust the published ENS
TEST key only, through their own `LicenseManager` bean (`TestLicensing`, `TestLicenses` signs
licenses with it); the library's own tests run against the products-page fixtures in
`backend/src/test/resources/ens-license-fixtures`.

## Connecting to a real directory

Set these in `.env` (release package), `portal.env` (native package) or the chart's values (Helm; see
its README), and set `DIRECTORY_MODE=ldap`. They map onto `backend/src/main/resources/application.yml`.
`DIRECTORY_MODE` defaults to `memory`, the built-in demo directory, whose administrator password is
public: the API **refuses to start** in that mode unless `DEMO_MODE=true` (every demo package and
compose file sets it) or it listens on a loopback address only (`SERVER_ADDRESS=127.0.0.1`), and logs
why at ERROR.

| variable | meaning |
|---|---|
| `LDAP_URL` | `ldap://` or `ldaps://` URL; `LDAP_STARTTLS=true` upgrades plain connections. Certificates are verified against the JVM trust store unless `LDAP_TLS_REJECT_UNAUTHORIZED=false`. Several servers of the same directory (replicas), separated by commas or spaces, are tried in order: the first that answers is used, and the pool returns to the first once it answers again |
| `LDAP_SERVER_SELECTION` | `failover` (default: the servers of `LDAP_URL` in order) or `round-robin` (in turn; every URL must then use the same scheme) |
| `LDAP_POOL_SIZE` | Connections the service account keeps open to the directory (default `10`). It is a limit: when all are in use, a request waits for one (at most `LDAP_TIMEOUT_MS`, default 10 s) rather than opening another. Long reads (exports, analyses, dashboards) use at most all but two of them, so page views and saves still get one. A list page the portal sorts itself is a long read someone is waiting for: it takes a free one of those at once, else one connection kept for such pages (with a pool of three or more), and gives up after `LDAP_TIMEOUT_MS` ("The directory is busy…") instead of queueing behind the background reads for up to a minute. Idle connections are checked every minute and replaced after 10 minutes. Size it to the concurrent requests one API instance serves; `ens_dsp_ldap_pool_checkouts_waited_total` rising steadily means it is too small |
| `LIST_SERVER_SORT` | `true` (default): a directory whose root DSE offers server-side sort and the virtual list view (Active Directory, 389 Directory Server and Red Hat Directory Server, OpenLDAP with the `sssvlv` overlay) sorts each list view search and returns only the page shown, with its count of every match. `false`: the portal always sorts (below) |
| `LIST_SORT_MAX_ENTRIES` | Most matches the portal reads and sorts itself for a list view, when the directory doesn't sort or refuses to for a search (default `10000`). It reads only the sort attribute of each match, keeps their order for a minute, and reads the entries of each page; with more matches the list says so ("10,000+ entries"). The order of a list as long as this setting is kept, whatever its value; above `100000` the API warns at startup that each kept order holds that many DNs (about 20 MB at 200,000, up to 20 orders) |
| `DIRECTORY_NAME` | the directory's display name (default `Directory`); its id is `default` |
| `LDAP_BIND_DN` / `LDAP_BIND_PASSWORD` | service account used for every read and write. `LDAP_BIND_PASSWORD_FILE` names a file holding the password instead (it wins when set and not empty; the Helm chart mounts it from a Secret, the native package uses `/etc/directory-services-portal/ldap-bind-password`) |
| `LDAP_BASE_DN` | default suffix (used by the DN browser) |
| `LDAP_USER_SEARCH_BASE`, `LDAP_USER_FILTER` | how to find a user at login (`{{username}}` is escaped) |
| `LDAP_USERNAME_ATTRIBUTE` | login name attribute (`uid`, `sAMAccountName`, …) |
| `LDAP_GROUP_SEARCH_BASE`, `LDAP_GROUP_FILTER` | group lookup (`{{dn}}`, `{{username}}`); `memberOf` is also used |
| `ADMIN_USERS`, `ADMIN_GROUPS` | portal administrators, separated by `;` |
| `PROTECTED_GROUPS` | further groups (DNs separated by `;`) that group owners who are not administrators may not add members or owners to, as for the administrators' groups; see [Group access](#group-access). Helm: `api.extraEnv` |
| `SELF_MATCH_TRUST_WRITERS` | `false` (default): self service that finds a user's entry by an attribute is refused while people with a write grant on another definition can change that attribute. `true`: allowed, as before; see [End users](#end-users). Helm: `api.extraEnv` |
| `DATA_DIR` | where `portal-config.json` (forms, definitions, grants, custom schema) and the audit log are stored. Each save keeps the previous version as `portal-config.json.bak`; if `portal-config.json` can't be read at start (a write cut short, a typo in a hand edit), the API starts from the backup, logs a warning and keeps the unreadable file as `portal-config.json.unreadable` |
| `AUDIT_DIR` | where the audit store goes (default `$DATA_DIR/audit`). `AUDIT_MEMORY_EVENTS` is still accepted but no longer used. Outputs and retention: `ENS_AUDIT_*`, see [Audit logging](#audit-logging) |
| `PORT` (the port the API listens on, default `3001`), `ENS_COOKIE_SECURE`, `SERVER_FORWARD_HEADERS_STRATEGY` | HTTP settings (see [Security headers and cookies](#security-headers-and-cookies)); session timeouts and sign-in lockout are under [Sessions](#sessions) |
| `LOGIN_HINT` | text shown on the sign-in page, for example a help-desk contact (default: none; with the built-in demo directory, the demo sign-in names) |
| `DEMO_DIRECTORIES` | with `DIRECTORY_MODE=memory` only: `2` runs a second built-in demo directory ("lab") next to the first, to try several directories without a real one (default `1`) |

Users sign in with their own directory password (the portal verifies it with an LDAP bind).
The service account needs read access to the schema and to the namespaces you expose, and write
access wherever portal users should be able to edit.

### Multiple directories

One portal can serve several LDAP directories (several forests, a directory per enclave), each with
its own servers (failover), service account, TLS settings, user and group lookup and
administrators. It needs the license feature `multi-directory`; failover within one directory
does not.

**Model.** Every **definition belongs to exactly one directory** (`directory`, its id), and
everything done through a definition happens there: browsing, search, create, edit and delete,
import and export, drop-down lookups, metrics, dashboards and analyses (an analysis may compare
definitions of different directories), webhooks and the integration API. A **signed-in user is
(directory, DN)**: the same user name or DN in two directories is two people. **Grants** name the
directory of their subject (`directory`; none: the definition's), so a grant matches only users,
and groups, of that directory; a definition may grant users of another directory. *Everyone can
read* means every signed-in user, of any directory. **Administrators** are listed per directory
(`ADMIN_USERS` / `ADMIN_GROUPS` of each) and administer the whole portal. **My profile** shows only
definitions of the user's own directory. Forms, the custom schema, dashboards and analyses are
shared by all directories; each directory's server schema is read and cached separately (*Schema*
and the APIs take `?directory=`). The audit record names the directory acted on
(`details.directory`) and the actor's (`details.actorDirectory`).

**Signing in.** With more than one enabled directory the login page asks which one holds the
account (a list, the last choice remembered on that browser) and sends it as `directory` with
`POST /api/auth/login`; without one, the first directory is used, as before. A picker rather than
trying each directory in turn: names may exist in several directories (different people), a
password is never sent to a directory it isn't meant for, and the lockout counts per directory.
With one directory nothing changes on the login page. **Certificate sign-in and single sign-on**
search every enabled directory whose `x509` / `sso` setting is on (the default), each with its own
`x509-user-filter` / `sso-user-filter` if set (else `X509_USER_FILTER` / the provider's filter);
in configured order. The first directory that holds a matching account wins, and must hold exactly
one (two there refuse the sign-in, as with one directory). When later directories also hold a
match, the user signs in to the first, the API logs a WARN naming the others, and the sign-in's
audit record lists them in `details.alsoMatched`. Order the directories, turn a directory's `x509`
or `sso` off, or give it a narrower filter to change which one wins. With `X509_MAPPING=subject-dn` only directories whose user search base holds the subject DN
are searched.

**Configuration.** `PORTAL_DIRECTORIES_<n>_<SETTING>` (n from 0; the first is the primary
directory), or the list `portal.directories` in a Spring configuration file. When set, the
`LDAP_*`, `LDAP_BASE_DN`, `ADMIN_*` etc. connection settings are not used:

| Setting (`PORTAL_DIRECTORIES_0_...`) | Default | Meaning |
|---|---|---|
| `ID` | (required) | 1-32 lower-case letters, digits, `-`, `_`; unique. Appears in URLs, audit records and payloads: don't change it once used. `default` is also what stored definitions of earlier versions name; when no directory has that id it stands for the first |
| `NAME` | the id | shown on the login page and to administrators |
| `URLS` | (required) | one or more `ldap://` / `ldaps://` URLs of the same directory, separated by commas or spaces |
| `SERVERSELECTION` | `failover` | or `round-robin` |
| `BINDDN`, `BINDPASSWORD`, `BINDPASSWORDFILE` | | the service account; prefer `BINDPASSWORDFILE` (a mounted secret) |
| `STARTTLS`, `TLSREJECTUNAUTHORIZED`, `TIMEOUTMS`, `POOLSIZE` | `false`, `true`, `10000`, `10` | as `LDAP_STARTTLS` etc. |
| `BASEDN`, `USERSEARCHBASE`, `USERFILTER`, `USERNAMEATTRIBUTE`, `GROUPSEARCHBASE`, `GROUPFILTER` | as the `LDAP_*` defaults | user and group lookup |
| `ADMINUSERS`, `ADMINGROUPS` | | this directory's portal administrators (`;`-separated) |
| `X509`, `X509USERFILTER` | `true`, (`X509_USER_FILTER`) | certificate sign-in looks here, with this filter |
| `SSO`, `SSOUSERFILTER` | `true`, (the provider's) | single sign-on looks here, with this filter (`{{value}}`) |

```bash
PORTAL_DIRECTORIES_0_ID=corp
PORTAL_DIRECTORIES_0_NAME=Corporate
PORTAL_DIRECTORIES_0_URLS=ldaps://dc1.corp.example:636,ldaps://dc2.corp.example:636
PORTAL_DIRECTORIES_0_BINDDN=CN=svc-portal,OU=Service,DC=corp,DC=example
PORTAL_DIRECTORIES_0_BINDPASSWORDFILE=/run/secrets/corp-bind-password
PORTAL_DIRECTORIES_0_BASEDN=DC=corp,DC=example
PORTAL_DIRECTORIES_0_USERFILTER=(&(objectClass=user)(sAMAccountName={{username}}))
PORTAL_DIRECTORIES_0_USERNAMEATTRIBUTE=sAMAccountName
PORTAL_DIRECTORIES_0_ADMINGROUPS=CN=Portal Admins,OU=Groups,DC=corp,DC=example
PORTAL_DIRECTORIES_1_ID=enclave-b
PORTAL_DIRECTORIES_1_NAME=Enclave B
PORTAL_DIRECTORIES_1_URLS=ldaps://ldap1.b.example ldaps://ldap2.b.example
PORTAL_DIRECTORIES_1_BINDDN=cn=portal,ou=system,o=enclave-b
PORTAL_DIRECTORIES_1_BINDPASSWORDFILE=/run/secrets/enclave-b-bind-password
PORTAL_DIRECTORIES_1_BASEDN=o=enclave-b
PORTAL_DIRECTORIES_1_X509=false
```

The API checks the list at startup and **refuses to start** on an id that is missing, malformed or
used twice, a directory without a URL, a URL that isn't `ldap://` or `ldaps://`, round robin over
mixed schemes, an invalid filter or an unreadable password file; the message names the setting,
never a password. It logs each directory (id, name, servers, failover or round robin) at startup.
Moving from `LDAP_*` to the list: give the first directory the id `default` (or any id: `default`
then stands for the first), and existing definitions and grants keep working.

**Upgrading stored data.** Definitions and grants saved by earlier versions have no directory: at
the first start they are given `default` and written back (version 2 of `portal-config.json`, or of
the shared database's configuration document); nothing else moves.

**Administration.** *Administration > LDAP directories* (`GET /api/admin/directories`) lists each
directory read only: name, id, servers in order, the server the latest connection went to, whether
it answers now, and whether the license enables it. The definition editor has a directory select
(and its DN browser and preview use that directory), the definitions list a directory column, and
*Permissions* a directory select for the user or group to grant to; all only when there are several
directories. `/api/admin/subjects`, `/api/admin/browse`, `/api/admin/preview`,
`/api/admin/schema`, `/api/admin/schema/refresh` and `/api/admin/forms/preview-options` take a
`directory` (none: the first).

**Health.** With one directory, `ldap` is UP or DOWN as before. With several it is UP while at least
one enabled directory answers, with `details.directories.<id>.status` (`UP`, `DOWN` with `error`,
or `DISABLED` when not licensed) and `details.degraded: true` while some don't: one directory down
doesn't take the portal out of service. It is DOWN when none answers. Directories are checked in
parallel and the check answers within 2 seconds: a directory that accepts connections but does not
answer by then is reported `DOWN` ("No answer within 2000 ms"), and is not asked again for 10
seconds after its check ends, so a hung directory never holds the probe past its timeout.

## Features

### Schema: pull, import, customize
*Admin → Schema*
- **Pull from directory** reads `subschemaSubentry` (RFC 4512) from the root DSE, including any
  non-standard object classes and attribute types.
- **Import** takes OpenLDAP `.schema` files, `cn=config` LDIF (`olcAttributeTypes`/`olcObjectClasses`)
  or raw schema descriptions.
- **Customize** any element, or create new ones. Custom definitions are stored by the portal and
  override server elements with the same OID or name. For example, you can add display names or
  describe a schema the server doesn't publish. **Export custom** gives you a `.schema` file to
  load into the server.
- The browser shows inheritance, MUST/MAY attributes, and single-/multi-value, and has a
  one-click **Create form** for any class.

### Forms (custom CRUD for any object type)
*Admin → Forms*
- Choose object classes (structural + auxiliary). The editor suggests the classes' MUST/MAY
  attributes and warns about schema problems, such as a multi-valued field on a `SINGLE-VALUE`
  attribute, a required attribute that's missing, or an attribute not allowed by the classes.
- Each field is **free text**, **text area** or **drop down**, and **single** or **multi-valued**.
- Drop-down options come from a fixed list or a **directory search** (e.g. pick a manager by
  name while storing their DN). You can optionally allow values outside the list.
- Directory-search options can be tuned:
  - **Load all options** (small sets) or **Search as you type** (people, devices, and
    other large sets). In search mode the form searches the directory after a set number of
    characters.
  - **Match typed text against** several attributes (e.g. `cn`, `uid`, `mail`). Each typed
    word must match one of them. Matching can be *contains*, *starts with* or *exact*.
  - **Most options shown**, **Sort by**, a **second line** under each option (e.g. `title`
    or `mail`), and a **label template** such as `{cn} ({uid})` (a value longer than 500 characters is cut in a label, with "…").
  - How long loaded lists are reused, in seconds.
  - **Test search** tries the settings while you edit. It shows the matches, the timing, and
    the exact LDAP filter.
  - Submitted values are always checked against the directory, including values beyond the
    display limit.
  - A directory's options are listed and searched only for someone who can set the field (it is
    editable for them, in the directory or on their own profile); others get just the labels of
    the values they are shown.
  - A password attribute (`userPassword`, `unicodePwd`, … by any name, option or OID) can't be a
    value, label, sort, search or second-line attribute, nor in a template or the drop-down's
    filter; the same goes for a directory's list, search and title attributes and its filters
    (the directory's own, and the two of its group access). A filter that matches on every
    attribute (`(:caseExactMatch:=x)`) is refused for the same reason: which entries it finds
    would answer questions about the values.
- Each field can also be required, read-only or self-service. You can add a format
  (email/phone/url/number/DN), a regex pattern, a max length, a placeholder, help text and a
  section. A live preview shows the result. The browser checks a pattern as values are typed
  when it can read it as the server does and it cannot run long. The server stops a pattern
  after 50 ms; a browser cannot, so it runs one only on values short enough that every way of
  matching them can be tried in a bounded number of steps: any value up to 4,096 characters for
  most patterns (`[A-Za-z]+`, `\d{1,3}(\.\d{1,3}){3}`), a few hundred characters for one with
  three open counts (`[a-z]+@[a-z]+\.[a-z]+`), and none at all for a pattern with an open count
  inside another or many in a row (`([A-Za-z]+ ?)+`, `[a-z0-9]+(-[a-z0-9]+)*`, `\d*\d*\d*\d*\d*x`).
  What the browser does not check, the server checks when the entry is saved; the form editor
  says which patterns that is, and up to which length a pattern is checked as it is typed when
  that is under 256 characters.

### Directory definitions (namespaces)
*Admin → Directory definitions*
- Each definition ties a form to a **base DN**, **scope** and optional **filter**. The server
  only reads or writes entries inside that namespace that match the filter. Every DN is
  checked with proper RFC 4514 parsing.
- **Read / write** or **read-only white pages**. A read-only definition can never be written
  through, not even by administrators.
- You can set list columns, quick-search attributes, the title attribute and the containers
  new entries go into. Use **Test namespace** to preview which entries match.
- **Find the signed-in user** (for My profile) can match on the entry DN, or on an attribute
  such as `member = user DN`, `acmeAssignedTo = user DN` or `uid = uid`.
- **Group access** (for definitions of groups) lets users look the groups up and ask to join.
  See [Group access](#group-access).

### Permissions
*Admin → Permissions*
- Grant **view** or **view and edit** on a definition to users or directory groups. Subjects are
  found by searching the directory. An overview matrix shows all grants.
- A definition can be readable by every signed-in user. Administrators have full access to
  read/write definitions.

### End users
- Directory list with search, sorting and paging. Entries can be viewed, created, edited
  (only changed attributes are sent, and changing the naming attribute renames the entry, after
  the other changes were made) and deleted. A create or change after which the entry would no
  longer match the definition's filter is refused (400), and so is a change of a group's members
  or owners, a sponsor's renewal or an approval that would.
- **Two people editing one entry.** A save over a field someone else changed after the form was
  opened is refused (412, `code` `entry_changed`) and names the field; the form then offers the
  current entry. Fields the other person didn't touch save as usual and keep their change. In a
  member list, members someone else added or removed meanwhile stay as they left them: only the
  editor's own additions and removals are made. Where the directory supports the LDAP assertion
  control (RFC 4528: its root DSE lists `1.3.6.1.1.12` under `supportedControl`), each write
  also carries the values it was computed from, so a change made between the portal's read and
  its write is refused (409, `code` `CHANGED`) rather than overwritten, and two owners removing
  each other at once leave the group one owner. Without it, a write is made as before.
- **My profile** shows every definition that can locate the user, and lets them edit their own
  self-service fields. A definition locates the user's entry by its DN, or by an attribute
  (*entry attribute equals the user's attribute*). Matching by an attribute is refused while users
  can edit either side of it in self service (the entry attribute in the definition's form, the
  user attribute in any self-service form: otherwise a user who can edit `mail` could claim a
  colleague's entry), and must find exactly one entry unless the user attribute is `dn` (entries
  that name the user, such as their devices). The form linter warns before a form makes a match
  attribute self-editable. It is also refused for a user who can change the user attribute on
  their own entry through an ordinary write grant on another definition (one holding their entry
  whose form lets them edit it), unless they may write the matching definition anyway: they would
  otherwise be one `mail` change away from a colleague's entry. And it is refused for everyone
  while people who are not administrators can change a matched attribute with a write grant on
  **another** definition of the same directory: the user's side of it on other people's entries
  (they would set their colleague's `mail` on an account of theirs, or their own on a
  colleague's), or the entry's side on entries the definition may match, where its form shows
  or lets users edit something theirs does not. Matching by the user's DN is left alone (whoever
  may write the naming attribute decides whose the entry is, as for devices assigned to a
  person): it is not refused, but where people with a write grant on another definition can set
  that attribute and the self-service form gives more than theirs, the form editor and the
  startup log say so (`Self service in "…": … It stays on`), so that the field can be made
  read-only for them if they should not decide it. An attribute written with options
  (`mail;lang-en`) counts as the attribute. The form editor warns when a form makes such a field
  writable, also when it is the matching definition's own form, and the API logs each
  definition it refuses at startup. Adding a write grant or a definition can turn a
  self-service page off without the editor having warned: the startup log is where that shows. `SELF_MATCH_TRUST_WRITERS=true` accepts the risk for an
  installation where everyone with such a write grant is trusted with every self-service page,
  and keeps matching as it was. Prefer an attribute nobody can change, such as the DN or
  `entryUUID`.
- **Export** a directory's entries, or the current search's, as CSV or LDIF; **import** CSV or LDIF
  (checked first) where the user may write; export and change a group's members in bulk. See
  [Import and export](#import-and-export).

### Group access
*Group access* in the menu, for every signed-in user, once a directory of groups has it turned on
(*Admin → Directory definitions → Group access*).
- **Find groups** by name or description, in the LDAP directory the user signed in to. Each group
  shows whether the user is a member, owns it or has asked to join. Looking groups up needs no
  grant on the definition: users see names, descriptions and owners, but only owners see members.
- **Request access** with a reason (optional, or required per directory). **My requests** lists
  the user's requests with their answers. An open request can be withdrawn. A reason, and an
  owner's note with a decision, is text of at most 1,000 characters: tabs and line breaks are
  kept (a vertical tab or form feed, which office applications paste for a line break, becomes
  one), other control characters are refused (`400`).
- **Requests expire**, when the directory sets a number of days (off by default): an open request
  nobody answered in that time is closed as *expired*. The requester sees that it expired, and
  after how many days, and can ask again. A job checks every 15 minutes; with several API
  instances one of them runs it and each request expires once. Like other scheduled work it
  pauses while the license is read-only.
- **Open groups**, when the directory names them with an LDAP filter (none by default): a group
  that matches, and takes requests at all, is joined at once with **Join**, without a request or
  approval. Meant for groups that give no access worth guarding.
- **Owners approve.** A group's owner attribute (default `owner`) names its owners: people, or
  groups whose members all approve. Anyone who may edit the definition, administrators included,
  can approve too. *To review* lists the requests they can decide, and the menu shows how many
  are waiting. For that count the portal reads the owners of the groups with open requests in
  one search per directory and keeps them for 30 seconds on each API instance, for everyone: a
  change made through the portal reads them again at once, and an owner changed in the directory
  by other means shows in the count within those 30 seconds. The list reads the owners each
  time it is opened (one search per directory, not one per request), and deciding a request
  always reads the group itself. Approving adds the requester to the group's member field (their DN, or their login
  name for `memberUid`). Rejecting leaves the group as it is. Either way the requester sees the
  decision and the owner's note. Nobody decides their own request. Several requests can be
  ticked (or *Select all shown*) and approved or rejected together with one note, at most 50 at
  once: each is decided on its own, and the answer lists those that could not be decided and
  why (for example one someone else has answered meanwhile).
- **Owners manage members** on the group's page: find people by name, login or e-mail to add
  them, and remove members. They don't need write access to the whole definition for this.
  Owners add only people (entries under the user search base that the sign-in filter matches);
  adding a group or another entry as a member takes write access to the definition. Members
  that aren't people are listed and exported by their DN's first value (RDN), not their name.
  **Add from a list** takes pasted logins, e-mail addresses or DNs, one per line (at most 200):
  the owner sees who was found, who was not and which lines several people match, then adds the
  people found in one step, with an end date if they want. **Export CSV** downloads the group's
  members (name, login, e-mail, DN, end date). Like the directory's member export it needs the
  directory editor's license, guards cells against spreadsheet formulas, holds at most
  `EXPORT_MAX_ENTRIES` members and is recorded as `data.exported`.
- **Time-limited membership.** A request may ask for access until a date; the approver may
  shorten it, not extend it. Owners can give the members they add an end date, and change or
  remove it later in the member list. Dates are whole days in UTC: the member belongs to the
  group through that day, and an hourly job removes them once it has passed (one instance runs
  it; like other scheduled work it pauses while the license is read-only). The member list and
  *My groups* show the end date.
  - With a **longest membership** set for the directory (in days; empty by default: no limit),
    every membership the portal grants ends within it: a request, an added member or a join
    without a date gets the longest, and an end date can be moved but not removed.
  - The portal keeps only the end dates it granted. Members added elsewhere have none. A record
    whose member is no longer in the group is dropped, and adding the person again without a
    date clears it. A member removed anywhere in the portal (the directory editor, the bulk tool,
    the integration API, an import) loses the end date at once, so being added again later
    doesn't bring it back. Renaming a group or a member in the portal keeps the end dates with
    them, and so does renaming an organizational unit above them (the open requests for its
    groups move too, and a request of someone renamed adds them under their new DN); deleting a
    group drops its end dates.
  - A member renamed or moved **outside** the portal (a move to another unit, say) keeps the end
    date as well: the portal stores the member's stable id with it (`entryUUID`, `nsUniqueId` or
    `objectGUID`, whichever the directory gives), and when the hourly run no longer finds the
    recorded DN in the group it looks the entry up by that id and moves the end date to the DN
    the group now holds (audited as `group.membership-end-date` by the system, with
    `details.previousMember` and `details.why` "member renamed in the directory"). This needs a
    directory that rewrites the group's reference to the member (referential integrity), and a
    member value that is a DN. An end date that is dropped because the member really left the
    group another way is audited too (`details.why` "member no longer in the group").
  - A group the directory definition no longer shows (its filter or base changed) keeps its end
    dates until it is back; they are dropped, and recorded as `group.membership-end-date` by the
    system with `details.why`, only when the group is gone from the directory, or when the
    directory or its group access is removed.
  - When the directory's answer to an approval or a member change is lost, the portal reads the
    group again: if the change is there, the end date stays and the request is approved.
  - One group or record the hourly job can't read or act on is logged and skipped; the others are
    handled.
  - A member the directory won't let go (for example the last member of a group whose form
    requires one) stays: `group.membership-expired` is recorded as failed, and the portal tries
    again a day later.
- **Owners manage owners**, where the directory allows it (off by default): on the group's page
  they add people as owners and remove any owner, person or group. The last owner can't be
  removed. Those who may edit the definition can do the same there.
- **Past requests.** On the group's page its owners see the group's closed requests, newest
  first, 20 a page: who asked and why, who approved or rejected it (or that it was withdrawn or
  expired), when, and the note. As long as the portal keeps them (a year).
- **Owners of an organizational unit create and delete its groups**, where the directory names
  the attribute that lists a unit's owners (none by default, so this is off). The units are the
  base DN's own entry and, with scope *sub*, the containers below it (`organizationalUnit`,
  `organization`, `container`, `domain`, `builtinDomain`, `locality`, `country`, `nsContainer`).
  The attribute names people, or groups whose members all count, as a group's owner attribute
  does. They don't need write access to the whole definition for this.
  - **New group** on the Group access page, for someone who owns a unit: they pick the unit if
    they own several and fill in the directory's own form for a new entry, so its required
    fields, its validation and the definition's filter apply. The group goes directly into that
    unit, and the server refuses any other parent. The creator becomes the group's owner and,
    where the form or the object class requires a member, its first member, unless they name
    others.
  - **Delete group** on the page of a group directly in a unit they own, after a confirmation
    that names the group. The directory is asked who owns the unit at that moment. Owning a
    unit gives nothing over the groups of the units below it. Open requests to join the group
    are closed as rejected with the note *The group was deleted.*, and its end dates dropped.
    A group deleted in the directory editor, the bulk tool or the integration API has its open
    requests closed the same way, by the portal (`group.access-rejected` by the system,
    `details.via` `group-change`); a group renamed there keeps them, under its new name.
    Approving a request for a group deleted outside the portal closes it (409, *The group no
    longer exists.*) instead of leaving it open.
  - Owning a unit does mean control of every group directly in it, owned or not: an owner can
    delete one and create a group of the same name, which they then own, with the members they
    choose (administrators' groups excepted, below). Give a unit's ownership only to people you would
    let own each group in it.
  - Owning a unit gives nothing else: no access to the directory's other pages, and no say over
    the members of groups one doesn't own. Those who may edit the definition keep creating and
    deleting in the directory editor, as before. Like that, both need the directory editor's
    license, and a license that isn't read-only.
- **Administrators' groups are guarded.** A group whose members are portal administrators (the
  directory's `ADMIN_GROUPS`, or an `SSO_*_ADMIN_GROUPS` entry given as a DN) is never open, and
  only an administrator or someone who may edit the definition can approve a request for it, add
  members or owners, change an end date, or delete or create it as an owner of its unit (403 for
  anyone else). Requests can still be made, and removing members works as for other groups. If
  the open-group filter matches such a group, the API logs a warning at startup. A group that is
  itself a **member of** an administrators' group is guarded the same way, whether or not the
  directory passes nested membership on at sign-in: where it does (Active Directory's chain
  rule, `memberOf` on 389 Directory Server and FreeIPA) its members are administrators, and
  where it does not they are one configuration change away. The portal asks the directory (the
  group's `memberOf`, and the group filter with the group's DN), follows the groups it finds up
  to five levels (50 groups), and keeps the answer for a minute, or until someone changes a
  group's members in the portal; a group nested with another tool is seen within the minute.
  When the directory can't say, the group's page shows it as guarded. `PROTECTED_GROUPS`
  (DNs separated by `;`) names further groups to guard, for example groups that an
  `SSO_*_ADMIN_GROUPS` entry names by a claim value rather than a DN, or ones that grant
  administrator rights in other systems.
- **My groups** lists the user's groups. Members can **leave** a group when its directory allows
  it; otherwise they ask the owners.
- **Settings** (per definition): the member field (automatic: member, uniqueMember or memberUid),
  the owner attribute, an LDAP filter for the groups that take requests (for example
  `(!(cn=domain admins))`; the others can be looked up but not requested), whether a reason is
  required, whether members may leave, whether owners may change owners (the owner attribute
  must then be a multi-valued field of the form), the days after which an unanswered request
  expires (empty: never; at most 365), an LDAP filter for open groups (for example
  `(cn=social-*)`; empty: none), the longest membership in days (empty: no limit; at most
  3650), and the owner attribute of organizational units (empty: off; there is no default,
  because the standard `organizationalUnit` class has no owner attribute: Active Directory has
  `managedBy`, other directories need a schema that allows one). The definition must be
  read/write.
- **Audit and webhooks.** Requests and decisions are audited (`group.access-requested`,
  `group.access-cancelled`, `group.access-approved`, `group.access-rejected`, and
  `group.access-expired` by the system). Every membership change is the usual `entry.update`
  event, and its `details.via` says why someone without write access could make it:
  `group-access-request`, `group-owner`, `group-leave` or `group-join` (an open group).
  Membership changes also send the `group.membership_changed` webhook. A change of owners by an
  owner is an `entry.update` with `details.via` `group-owners`. An end date set, changed or
  removed is `group.membership-end-date`. A member removed after their end date is an
  `entry.update` by the system with `details.via` `group-membership-expired`, the webhook, and a
  `group.membership-expired` event. A group created or deleted by an owner of its organizational
  unit is the usual `entry.create` or `entry.delete`, with `details.via` `group-container-owner`
  and the `entry.changed` webhook an editor's create or delete sends; the open requests closed
  with a deleted group are `group.access-rejected` with the same `via`.
- Requests are kept in `group-access-requests.json` in the data directory, or in the shared
  database's `dsp_access_request` table (Flyway V15; one row per request) when one is configured.
  Closed requests are kept for a year (at most 5,000; requests their requester withdrew are
  counted apart, the newest 20 of each requester and 1,000 in all, so withdrawing cannot push
  decisions out of the history); the audit trail keeps them for good. End
  dates are kept in `group-membership-expiries.json`, or in the shared database's
  `dsp_group_membership_expiry` table (Flyway V13). A file found at the first start with the
  database is imported once and renamed `*.json.imported`.
- The demo turns it on for *Groups*. Carol Chen owns the unit `ou=groups` (the demo names a
  unit's owners in `seeAlso`, the one DN attribute the standard class allows), so she creates
  and deletes groups there. She also co-owns *engineering* (and may change its owners),
  *directory-admins* doesn't take requests, *social-club* is open, and requests expire after 30
  days.

#### Governed mode

With the ENS identity governance console (syncd's console) in charge of who holds which
group, the portal hands its group requests to the console's approval workflows instead of the
groups' owners.

| Setting | What |
| --- | --- |
| `GOVERNANCE_URL` | The console's address, e.g. `https://syncd.example.com`. Empty: governed mode off. It must be https, since the token is sent to it: the API refuses to start with an http address other than a loopback one |
| `GOVERNANCE_ALLOW_HTTP` | `true` accepts an http `GOVERNANCE_URL` where something else (a service mesh, a tunnel) encrypts the traffic; a warning is logged at start-up. Default `false` |
| `GOVERNANCE_TOKEN` (or `GOVERNANCE_TOKEN_FILE`) | A console API token with the scope `governance:delegate`, made by a governance administrator |
| `GOVERNANCE_SYSTEMS` | Which directory's groups belong to which governance system: `dir-a=<system id>;dir-b=<system id>`, or `*=<system id>` for every directory. A directory not listed stays ungoverned |
| `GOVERNANCE_PORTAL_URL` | Where people follow their requests in the console (its *My requests* page); by default `GOVERNANCE_URL` |
| `GOVERNANCE_REQUEST_OPEN_DAYS` | An open governed request is closed in the portal after this many days, with the note *The governance console did not decide it in N days.* Default `180`; `0`: never. Set it above the longest the console's workflows can take |

In the Helm chart: `integrations.governance.url`, `.portalUrl`, `.systems` (a map) and
`.token` (`value`, or `existingSecret` and `existingSecretKey`).

What changes for a governed directory:

- **Requesting** a group asks the console, on the user's behalf (`on_behalf_of`, their login
  name, which must be their login in the console's identity source; when one console system
  serves several directories, their logins must be unique across them, and the API logs a
  warning at startup naming such a system). The portal keeps its own
  record with the console's request id, and the `group.access-requested` audit event says
  `governed: true` and `governanceRequest`. The record is made first, so a second click or a
  request over the limit of open requests is refused (409) before the console hears of it, and
  one the console refuses is removed again. The record's id goes with it as the
  `Idempotency-Key` header, for a console that makes one request of a submission sent twice.
  When the console gives no answer (a timeout, an error of its own), the record is kept and the
  user is told (502) that the request is kept and will be sent again. The portal then sends it
  again under the same key: when the user asks again 30 s or more later, and from the job
  below. A request still not confirmed by the console 10 minutes after it was made is cancelled
  with the note *It could not be sent to the governance console.*, so the user can ask again.
  A console that ignores the key may then hold a request the portal does not: it is decided
  there all the same.
- **Owners don't decide**: approve and reject answer 409 with a link to the governance portal,
  and such requests don't appear under *To review*. The console's workflow decides.
- **Groups governance closes** (not requestable there, or computed by a syncd rule) show as
  closed to requests. Lookups are cached for five minutes; when the console can't be reached,
  groups show as closed rather than offering a request that would fail. A group search waits at
  most 1.5 s for the console: groups it hasn't answered for by then show as closed, and are
  offered on a later search once its answer has arrived. The portal has at most 16 lookups out
  at once, for every search together; a search waits for its turn within its 1.5 s, so a console
  that answers in tens of milliseconds is asked about all the groups of a page (up to 100) on
  the first view. A lookup times out after 4 s, the whole answer included (one that starts and
  then stalls fails like one that never came), and a failure is remembered for a minute; after
  five failures in a row the portal stops asking for 30 s, then tries one lookup.
- **My requests** reads the state of the open governed requests from the console and mirrors it:
  completed becomes approved, rejected and failed become rejected, cancelled becomes cancelled;
  the link opens it in the governance portal. A governed request is withdrawn there, not here.
  The console is asked about them together and the page waits at most 1.5 s: a request it
  hasn't answered for by then is shown as last stored, and is brought up to date by the next
  look or by the job below.
  Every 15 minutes a job (one instance runs it; it pauses with the license like other scheduled
  work) does the same for up to 200 open governed requests, taking turns, so decisions are
  followed even when nobody opens the page. A request the console answers "not found" for is
  cancelled with the note *The governance console no longer has this request.*, but only when
  it answered so in an earlier run too (a token that can't read requests for a while answers so
  for all of them), and only once the console has answered for another request in that run or
  knows the request's group: a wrong `GOVERNANCE_URL` doesn't close them all. The earlier answer
  is remembered per instance, in memory. The job also closes requests open longer than
  `GOVERNANCE_REQUEST_OPEN_DAYS`.
- **End dates**: a request's *until* goes to the console as the item's end (`ends_at`, the
  start of the day after); the console's workflow, not the portal, sets the membership's end.
  The portal's `requestExpiryDays` doesn't expire governed requests: the console's timeouts
  apply.
- **Open groups** are not joined at once: in a governed directory every join is a request.
- **Owners still manage members** directly. To tell the console about those changes, add a
  webhook (*Integrations → Webhooks*) for `group.membership_changed` to the console's
  `/api/v1/governance/ingest/dsp`, with the signing secret the console shows when you add the
  portal under *Governance → Workflows → Portals reporting group changes*.

### Entry expiry (contractors, guests)

Entries that end on a date: a contractor container, guest accounts. In the form, give the end
date field the format **Date** (`yyyy-mm-dd`; a generalized time such as `20261231000000Z` is
read too, and kept in that form when changed), and have a field holding the sponsor's DN (the
format **Distinguished name**, or a directory drop down of DNs). Then on the directory
definition, under **Entry expiry**, pick the two fields, the days of warning (default 14) and
the longest extension (default 180 days from today).

- **Each day** (06:07 UTC, on one replica) the sponsor of every entry ending within the days of
  warning is mailed, the `entry.expiring` webhook event is sent (`definitionId`, `dn`, `name`,
  `endDate`, `daysLeft`, `sponsors`), and the notice is audited as `entry.expiring`.
- **Sponsors** see their entries under **Sponsored entries** (shown once they sponsor
  something) and move the end date out, never in, and at most the longest extension from
  today, without write access to the definition. The change is an `entry.update` with
  `details.via = "sponsor-renewal"`. A renewal replaces the end date it read: when the date
  was changed in between (another sponsor, the form), it is answered 409 and the page shows the
  entry as it now is. Every signed-in page asks which entries the person
  sponsors, in one search with the ordinary time limit (`LDAP_TIMEOUT_MS`): index the sponsor
  attribute for equality in the directory, or that search is slow on every page and fails
  when it takes longer than the limit.
- **Mail**: `SMTP_HOST`, `SMTP_PORT` (587), `SMTP_USERNAME`, `SMTP_PASSWORD`, `SMTP_STARTTLS`
  (true) and `MAIL_FROM`; with the Helm chart, in `api.extraEnv`. Without `SMTP_HOST` nothing is
  mailed; the notices are still audited and sent as webhook events. The mail server is not part
  of the health checks.
- syncd can read the container as a source and end each person's accounts on the date
  (`effective_until`): see `examples/contractors-from-ldap.yaml` in syncd.

### Metrics
*Metrics* (every signed-in user)

Statistics and charts computed live from the directories. Every chart reads one directory
definition, so it only ever covers entries the viewer is allowed to read.

- **Directory overviews** (out of the box): a ready-made dashboard for each directory, generated
  from its form: entry count, new entries per month (`createTimestamp`), a breakdown for every
  drop-down field and e-mail domain, containers (sub-tree directories), values per entry for
  multi-valued links (e.g. group members) and how completely each field is filled in.
- **Dashboards**: administrators combine charts from any directories into dashboards, and share
  them with all signed-in users or keep them for administrators. A viewer sees charts from
  directories they can't read as locked.
- **Explorer**: anyone can build a chart from a directory they can read and watch it update as
  they configure it. The settings live in the URL, so a chart can be bookmarked or sent to a
  colleague; administrators can add it to a dashboard. Every overview and dashboard chart has a
  button that opens it in the explorer to customize.

| Measure | Shows | Charts |
|---|---|---|
| Count | number of entries | number |
| Breakdown | entries per value of an attribute, top N with the rest as "Other", entries without a value as "(none)"; optionally split by a second attribute | bars, columns, donut, stacked bars, table |
| Completeness | share of entries with a value, per attribute | bars, table |
| Over time | entries per day, week, month, quarter or year of a date attribute (GeneralizedTime or ISO dates), optionally as a running total | columns, line, area, table |
| Numbers | count, average, median, lowest and highest, plus a histogram, of numeric values or of how many values each entry has | columns, number, table |

Values can be grouped before counting: lower/upper case, e-mail domain, the name in a DN (e.g.
a manager's `uid`) or its parent container, the first N characters, a regular expression's first
group, or a date's year, quarter, month, week or day. Dates are grouped in UTC, whatever the
browser's or server's time zone (a time of 23:30 on 31 March in UTC+2 counts as 31 March, one of
01:30 on 1 April in UTC+2 as 31 March too); weeks start on Monday. Drop-down values are shown with their
option labels (so `manager` DNs show as people's names). An extra LDAP filter narrows any chart.

Every chart has a table view and a CSV download. Once computed, a page's results stay as they are
while the portal is open in the browser: going back to the metrics home page, an overview or a
dashboard shows them again, with the time they were computed, and does not compute them again.
**Refresh** (**Refresh counts** on the home page) recomputes them; saving a dashboard recomputes
that dashboard. After the browser page is reloaded, the server answers from its own cache for
`METRICS_CACHE_SECONDS` and computes afresh after that, or as soon as the portal's configuration
changes (a directory definition, a form, the schema, any administrator's change; on other API
instances within `DSP_CONFIG_REFRESH`). Changes to the directory's own entries show after the cache
time, or at once with **Refresh**. Charts that read the same directory share
one paged scan of it; identical charts on one dashboard are computed once, and when several people
ask for the same chart at the same time it is computed once for all of them. Charts that take
longer than `METRICS_WAIT_MILLIS` to compute continue in the background (see
[Background tasks](#background-tasks)). A chart that can't be computed from the entries shows an
error on its own; the dashboard's other charts are unaffected.

- Administrators may chart any attribute of a directory's object classes. Everyone else is
  limited to the attributes the directory shows them (form fields, list columns, title) and the
  entry timestamps. Extra filters follow the same rule, so a filter can't be used to probe
  values the user couldn't otherwise see. Password attributes can never be charted or filtered
  on.
- User-supplied regular expressions run with a time budget (50 ms per value, 2 s per chart), so
  a pathological pattern fails that chart instead of tying up the server. Patterns the budget
  can't stop are refused when they are entered: counts above 1000, a repeated part that can match
  nothing (such as `(a*)+`), back-references, a lookbehind inside another lookaround, and a
  lookbehind whose longest and shortest match differ by more than 31 characters or that has no
  longest match (`(?<=a+)`; write `(?<=a{1,8})`). A lookbehind of a fixed length, such as
  `(?<!\.)` or `(?<=\d{3})`, is accepted. Values longer than 4096 characters are not matched.
- At most `METRICS_MAX_ENTRIES` entries are read per directory; larger results are marked as
  partial.
- A breakdown tells apart at most 20,000 distinct values; values first seen after that are
  counted under "Other" (shown as, say, "Other (19995+)") and the chart says so. An "over time"
  chart shows at most its last 1000 periods; a running total still includes earlier entries.
- A split breakdown keeps at most 200,000 combinations of value and split value apart, and
  10,000 of one entry (a group with thousands of members, split by its members); the rest are
  counted under "Other" and the chart says so. What the charts of one request keep in memory
  while a directory is read is limited too: a quarter of the heap shared by the chart threads
  (58 MB with the packaged heap), or `METRICS_JOB_MEMORY_MB`. A chart that would pass it fails
  with "This chart has more distinct values than one request may keep in memory" and the
  others finish. Charts that differ only in how many values they show, their order, or whether
  entries without a value are shown are counted once.

### Data analysis
*Admin → Data analysis*

Saved analyses that run on demand against live data, always as [background tasks](#background-tasks):
**Run** returns at once, the page shows progress (and can be left), and the latest result of each
saved analysis is kept on disk (`<DATA_DIR>/analysis-results/`) to reopen later. It is marked as
out of date when the analysis settings change afterwards. Running with unsaved changes keeps the
saved result and shows the draft's result separately; each user keeps one draft result, which the
next draft run replaces once it succeeds. A saved analysis's task keeps only the run's
summary: its findings are the stored result's, until the analysis runs again. A run's counts cover every entry read;
the list of individual findings is capped at `ANALYSIS_MAX_ISSUES` (default 50,000). At most
`METRICS_MAX_ENTRIES` entries are read per source; in a comparison, a key not found in a source
that was cut there is counted as *not checked*, not as missing. A pattern rule (or a form
field's pattern) may spend `ANALYSIS_PATTERN_SECONDS` (10) matching in one run; after that the
rule is skipped on the remaining entries and the result says on how many. Deleting an analysis
cancels its runs and removes its stored result; a result left behind by a run that ended after
the delete is removed at the next start. The
server pages, filters and searches the findings, so large results stay fast in the browser. The
CSV download includes every finding that matches the current filters, not just the page shown.
Each finding links to the entry.

- **Comparison** of two to six directories (or filtered parts of directories). Entries are
  matched by a key attribute per source (e.g. `uid`, `mail` or `employeeNumber`), and the run
  reports keys missing from some sources, keys used by more than one entry in a source, and the
  compared attributes whose values differ. Attributes can be named differently per source.
  Comparisons can ignore case, extra spaces and the order of multiple values; DNs always compare
  in normalized form.
- **Quality check** of one to six directories, with any of these rules per attribute (each an
  error or a warning):

  | Rule | Finds |
  |---|---|
  | Is present / has a single value | missing or multiple values |
  | Is unique | values used by another entry, within each source or across all of them |
  | Matches a pattern / has a valid format | values that don't match a regular expression, or aren't a valid e-mail address, phone number, URL, number, integer, date or DN |
  | Is one of a list / has a length between | values outside a list, or too short or long |
  | Refers to existing entries | DN values (e.g. `manager`, `member`) that point at entries that don't exist |

  **Check every form field's rules** adds the rules already configured on each directory's form
  (required, single value, format, pattern, maximum length and drop-down options), so the data
  can be checked against what the portal would accept today.

The demo includes two dashboards (*Workforce*, *IT assets and groups*) and two analyses
(*Staff vs. white pages*, *People data quality*). Creating, changing and deleting dashboards
and analyses is recorded in the audit log.

### Background tasks
*The bell in the top bar*

Analyses, and metrics that take a while, run on the server independently of the browser:

- Analyses always run in the background. Metrics run in the background when they take longer
  than `METRICS_WAIT_MILLIS` (2 s by default); quicker ones are answered right away as before.
- While a task runs, its page shows what it is doing ("Reading Devices"), how many entries it has
  read and, once a source has been read before, how far along it is. It can be cancelled.
- The page can be left or closed. When the task finishes, the portal announces it with a link to
  the result: a notification in the portal and, if allowed ("Notify me on this device"), a
  desktop notification while the tab is in the background. Tasks whose page is open are not
  announced; the page simply shows the result.
- The bell lists the user's recent tasks with their progress, outcome and links. Opening a result
  shortly after it finished (15 minutes, or `METRICS_CACHE_SECONDS` if longer) shows it without
  computing it again; asking for the same thing while it runs joins the running task.
- A chart being tried out (the explorer, the dashboard editor's preview and chart dialog) is a
  new computation on every change. One still running when its chart is changed is cancelled and
  not announced, so quick changes leave one computation running, not one per change. Leaving
  the page with a computation running lets it finish and announce itself as before; only the
  chart dialog, which nothing leads back to, cancels its computation when it is closed. A second
  tab of the same browser showing the very same chart shares the computation: the tab that moves
  on asks the others first and leaves it running when one of them is waiting for it. A tab that
  asks for the chart in that same moment, or the same person in another browser, can still see
  it cancelled ("The computation was cancelled"); changing or refreshing the chart there
  computes it again.
  Dashboards and saved analyses are never cancelled this way.
- Tasks belong to the user who started them. Each user can have `JOBS_MAX_ACTIVE_PER_USER` tasks
  running or queued. At most 500 analysis and import tasks wait for a thread (as many as the
  server keeps tasks, `portal.jobs.max-jobs`); past that a new one is refused (429) until some
  finish. Cancelling a queued task removes it at once,
  with what it holds (an import's file). Metrics and analyses have separate worker pools (`JOBS_METRICS_THREADS`,
  `JOBS_ANALYSIS_THREADS`), so a long analysis never holds up dashboards. One user's metrics tasks
  use at most half of the metrics threads; their other tasks wait their turn (shown as queued). A
  metrics task stops (fails) after `JOBS_METRICS_TIMEOUT_MINUTES` (10), an analysis after
  `JOBS_ANALYSIS_TIMEOUT_MINUTES` (60); either setting counts as at most a year (there is no
  value for "no limit"). An import has no time limit, because stopping one
  half-way would leave no report of the rows already written (it is bounded by the upload limit
  and the directory time-outs, and can be cancelled). Finished tasks are kept for
  `JOBS_RETAIN_MINUTES`, except those answered within their request (a quick chart): they are
  kept only while the same request can reuse them, at least a minute. When the server holds its
  most tasks (`portal.jobs.max-jobs`), it drops those first, then the oldest finished task of
  whoever holds the most, so one user's requests don't push out another's results.
- A result is shown only while the user may still read what it was computed from: the
  directories it read, and for a chart computed as an administrator, the administrator role
  (otherwise 403; run it again).
- Tasks live in the API's memory: a restart cancels running ones (saved analysis results on disk
  are kept). Run a single API instance.

### Integration API (`/api/v1`)
*Administration → Integrations → API tokens*

Other systems search and read directories, change entries and manage group members through a
versioned REST API, described by an OpenAPI 3 document at **`/api/v1/openapi`** (`.yaml` for YAML;
public, its server is `PORTAL_PUBLIC_URL`). CI generates it with the tests and keeps a copy in
[`backend/openapi/dsp-api-v1.json`](backend/openapi/dsp-api-v1.json).

| Call | Scope |
| --- | --- |
| `GET /api/v1/directories`, `GET /api/v1/directories/{id}` (fields of its form) | `entries:read` or `groups:read` |
| `GET /api/v1/directories/{id}/entries?q=&page=&pageSize=`, `GET …/entry?dn=` | `entries:read` |
| `POST …/entries` `{parentDn, values}`, `PATCH …/entry?dn=` `{values}` | `entries:write` |
| `DELETE …/entry?dn=` | `entries:delete` |
| `GET …/members?dn=[&attribute=]`, `POST …/members?dn=` `{add: [], remove: []}` | `groups:read`, `groups:write` |

```bash
curl -H "Authorization: Bearer $DSP_TOKEN" "https://portal.example.com/api/v1/directories/staff/entries?q=smith"
```

- **Versions**: `GET …/entry` answers with an `ETag`, the entry's version (also its `version`
  field). A `PATCH` with `If-Match: "<version>"` is refused with 412 (`code` `entry_changed`) when
  the entry has changed since; without `If-Match` it is made as before. Either way, a change that
  lands on values changed meanwhile is refused with 409 (`code` `CHANGED`) where the directory
  supports the assertion control ([End users](#end-users)).
- **API tokens**: an administrator creates one with a name, scopes, an expiry (at most
  `API_TOKEN_MAX_DAYS`, default 365), optionally a list of directories and its own rate limit. The
  value (`dspat_…`) is shown once; only its SHA-256 is kept. Tokens can be revoked at once (with
  several instances, the others see it within `DSP_CONFIG_REFRESH`; one that cannot reach the
  database stops accepting tokens after `DSP_TOKEN_OUTAGE_LIMIT`, see
  [High availability](#high-availability-several-api-instances)); the
  list shows each token's last use. Creating and revoking are audited (`api.token-created`,
  `api.token-revoked`).
- **Never more than its creator**: a token acts as the administrator who created it, with their
  rights *as the directory has them at the time of the call* (read again at most once a minute), narrowed by
  its scopes and directories. If they lose a permission or their entry, so does the token, and a
  creator whose account the directory marks disabled or locked (`nsAccountLock: true`, Active
  Directory's ACCOUNTDISABLE flag in `userAccountControl`, or `pwdAccountLockedTime`) makes every
  call fail with 401 `token_owner_disabled` until the account is enabled again.
  Rights a single sign-on provider asserted at their sign-in don't carry over. Every call goes
  through the same checks, namespace, form validation and audit trail as the portal's pages; the
  audit events of a token's changes name it (`details.apiClientId`, `authMethod: api-token`).
- **Only for `/api/v1`**: a token opens nothing else, and `/api/v1` accepts nothing but a token
  (no session cookie), which is why it needs no CSRF header. No session is created; the token is
  never logged. Missing, unknown, expired or revoked tokens get 401 (and an `access.denied` audit
  event, collapsed like other denials); a missing scope 403 `insufficient_scope`.
- **Rate limit**: `API_RATE_LIMIT_PER_MINUTE` (default 120) per token unless the token sets its
  own; over it, 429 with `Retry-After`. The count is kept in each API replica's memory, so with
  several replicas a token can make up to the limit on each. An address that presents more than
  `API_FAILED_TOKEN_LIMIT_PER_MINUTE` (30) unknown, expired or revoked tokens a minute gets 429
  instead of 401 for further bad ones (an IPv6 client counts by its /64 network; the refusals
  are recorded as `access.denied` with the reason `api_token_rate_limited`, folded per network and minute). Only failures count, and a request with a valid token is
  never refused by it; the address is the client's as the web tier forwards it (the same one
  sign-in throttling uses), so integrations behind one proxy don't lock each other out. That needs
  `SERVER_FORWARD_HEADERS_STRATEGY=framework` behind a proxy that overwrites `X-Forwarded-For`
  (every package and the chart set it): with `none` every request seems to come from the proxy, and
  one client's bad tokens make every caller behind it get 429. The API warns at startup when it
  is evidently behind a proxy (`X509_SOURCE=header`, or `SERVER_ADDRESS` on loopback) with `none`.
  A proxy in front of the web tier (an ingress controller, a TLS proxy) hides the client the same
  way unless it is listed in `WEB_TRUSTED_PROXIES` ([Security headers and cookies](#security-headers-and-cookies)).
  With the shared database these per-address counts (and the single sign-on start limit) are kept
  in it (`dsp_rate_limit`), so they hold across replicas; should the database fail, a replica
  counts in its own memory meanwhile (a warning at most once a minute). The per-token limit is
  always per replica.

### Webhooks
*Administration → Integrations → Webhooks*

The portal sends an HTTPS `POST` (JSON) to each enabled webhook subscribed to an event, for
changes made in the portal, through the API or by an import:

| Event | When |
| --- | --- |
| `entry.changed` | an entry was created, updated (or renamed) or deleted (`data.operation`, the changed attribute names; for a delete, every attribute the entry held) |
| `group.membership_changed` | member, uniqueMember or memberUid values were added or removed (`data.added`, `data.removed`) |
| `form.submitted` | an entry form was saved: create, update, or a user's own profile (`self_update`) |

A webhook can be limited to some directories. "Send test event" queues a `ping`. Each request
carries `X-DSP-Event`, `X-DSP-Event-Id`, `X-DSP-Delivery`, `X-DSP-Timestamp` and
`X-DSP-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256 of "<t>.<body>" with the webhook's secret>`.
The secret (`whsec_…`) is shown once when the webhook is created or its secret renewed. Receivers
should recompute the signature over the raw body, compare in constant time, and reject
timestamps more than five minutes old:

```python
expected = hmac.new(secret.encode(), f"{t}.".encode() + body, hashlib.sha256).hexdigest()
ok = hmac.compare_digest(expected, v1) and abs(time.time() - int(t)) < 300
```

- **Delivery**: a 2xx answer delivers; anything else, including a redirect (never followed), is
  retried after 30 s, 2 min, 10 min, 30 min, 1 h, 3 h and 6 h, each plus up to a fifth of it at
  random (so deliveries that failed together are not all retried in the same second), up to `WEBHOOK_MAX_ATTEMPTS`
  (default 8); then the delivery fails and `webhook.delivery-failed` is audited. Each attempt has
  an overall deadline, `WEBHOOK_SEND_TIMEOUT` (20 s: name lookup, connect, TLS, request and answer
  together).
  A receiver that gives **no answer at all** (connection refused or timed out, TLS failure, no
  answer within the deadline, or its address refused by the guard below) is backed off as a whole:
  the webhook is held for one backoff step from the end of that attempt, and none of its deliveries
  is sent before then, so a dead receiver costs one attempt per backoff step however many
  deliveries wait for it, and doesn't hold up the others. The hold is one fact about the webhook:
  the deliveries behind the one tried are not changed, however many there are. The delivery that
  was tried stays the first in line, so its attempts count on from step to step; when it runs out
  of attempts it fails (audited) and the next one starts at the first step. The delivery log shows
  the hold as the next attempt time of what waits. "Send test event", a change of the webhook's
  URL and a new signing secret end the hold (the test event goes out after the deliveries already waiting). A receiver that
  answers with an error status is retried per delivery, as above.
  **Deliveries don't wait for ever**: one that has waited longer than `WEBHOOK_MAX_AGE` (default
  `72h`; `0` for no limit) fails with that reason. An hourly pass does this (at most 50,000
  deliveries a run; the following runs finish a larger backlog) and audits
  `webhook.delivery-expired` once per webhook and pass, with how many expired. The webhook stays enabled: when its receiver is back it gets what is newer than
  the limit, and the events before that are in the audit trail. Disabling or deleting a webhook
  fails what waits for it: the first 5,000 before the request is answered, the rest right after.
  Deliveries go out oldest first, in runs of at most 20 attempts: while deliveries are due, one run
  follows another; otherwise a run starts every couple of seconds. Up to 4 webhooks are sent to at
  once, each one request at a time. One webhook gets at most 10 attempts and 20 s of a run (so a
  slow receiver can't take every run), and no attempt starts after `WEBHOOK_RUN_BUDGET` (40 s), so
  a run ends within that plus one `WEBHOOK_SEND_TIMEOUT`. An unexpected error while recording an
  attempt counts as a failed attempt of that delivery, and the run goes on.
  Delivery is **at least once**: an attempt whose answer was lost is made again with the same
  `X-DSP-Event-Id`, so receivers should drop events they have already handled. **Order is not
  guaranteed**, not even per webhook: deliveries go out oldest first, but one being retried
  arrives after newer ones, and with several API instances two of them may send at the same time.
  A receiver that needs the latest state should compare the events' times, or read the entry. The delivery log
  (per webhook, with each payload) keeps finished deliveries for `WEBHOOK_LOG_RETENTION` (30 days;
  alone, also at most the last 2,000). Timeouts: `WEBHOOK_CONNECT_TIMEOUT` (5 s),
  `WEBHOOK_READ_TIMEOUT` (10 s). Webhooks connect directly (no HTTP proxy).
- **SSRF guard**: the URL must be `https://` without credentials, and every address its host
  resolves to must be public: loopback, link-local, private (RFC 1918, IPv6 unique-local),
  carrier-grade NAT, multicast, reserved and documentation ranges, and IPv6 forms embedding such an
  IPv4 address, are refused, both when the webhook is saved and again at every delivery, which
  then connects to exactly the address it checked (so changing DNS answers can't redirect it).
  `WEBHOOK_ALLOWED_HOSTS` (host names or `*.example.com`, `;`-separated) lets named hosts reach
  internal addresses; cloud metadata and credential addresses (169.254.169.254, 169.254.170.0/24,
  100.100.100.200, 192.0.0.192, 168.63.129.16, fd00:ec2::/32, fd20:ce::/32) are refused regardless.
  A save waits at most 5 seconds for the host name to resolve.
- **Storage**: alone, `DATA_DIR/webhooks.json` and `webhook-deliveries.json` (pending deliveries
  survive a restart; the outbox file is written every couple of seconds, not per change, so a
  crash loses at most the deliveries queued in those seconds, and it holds at most 100,000 waiting
  deliveries or 32 Mi (33,554,432) characters of their payloads: beyond that new ones are dropped, logged and audited as
  `webhook.delivery-dropped`, which names the webhook that has the most waiting. With more than
  one webhook enabled, a webhook's own waiting deliveries may take no more than what is still
  free, so one dead receiver stops at half of each limit, two at three quarters, and the others'
  events are still queued; with one webhook the whole limit is its own. Which webhooks are held is
  kept in memory, so after a restart a dead receiver gets one attempt before it is held again);
  with the shared database, the `webhooks` document, the `dsp_webhook_delivery` table, where each
  due delivery is sent by one replica, and `dsp_webhook_hold` (the webhooks that are held, for all
  replicas). There the number of waiting deliveries is limited by their age only.
- **No event lost with the database**: an entry change's deliveries are written in the same
  transaction as its audit event, so both are stored or neither is (then the change is answered
  503, unaudited, as any change whose audit event can't be stored); nothing waits in a replica's
  memory. Should only the delivery rows fail while the audit event is stored, the change is kept
  in that replica's memory (up to 10,000 changes, in order) and queued by the next delivery run.
  Alone (no database), a change whose deliveries can't be written to the outbox file is kept in
  memory the same way; there only the instance stopping before it is queued loses it.
- **Signing secrets at rest**: with `DSP_SECRETS_KEY` (or `DSP_SECRETS_KEY_FILE`: 32 random bytes in
  base64, `openssl rand -base64 32`) they are stored encrypted: each with its own random AES-256
  key (AES-GCM, bound to its webhook), stored wrapped by `DSP_SECRETS_KEY` (AES-GCM), as
  `dspenc:v1:<key id>:...`. A secret stored before the key was set keeps working and is encrypted
  at the next start (and by any change of the webhooks). Without the key they are stored as they
  are (a warning at every start), readable only by the portal's user and by whoever can read the
  database. **Back up the key apart from the data**: a backup of `DATA_DIR` or the database is of
  no use for the secrets without it, and without the key the webhooks can't sign (rotate each
  secret to recover). Every replica needs the same key; the API refuses to start when the stored
  secrets were encrypted with another key, or while none is set, naming the key ids. There is no
  re-keying: to change the key, delete the webhooks, set the new key, restart and create them
  again (their receivers get new secrets).
  New release-package `.env` files and new Helm installations get a random key (see Upgrade notes).
  Secrets are never returned by the API again, logged or audited. Changes to webhooks are audited
  (`webhook.created`, `.updated`, `.secret-rotated`, `.deleted`) with the URL's host only.
- `WEBHOOKS_ENABLED=false` stops sending and creating webhooks. Deliveries already queued stay
  queued; changes made while it is off are not queued (so the outbox can't grow unattended), and
  finished deliveries are still forgotten after the retention.

### Import and export
- **Export**: on a directory page, *Export CSV* or *Export LDIF* downloads the entries matching the
  search (all of them without one), read page by page from the directory, up to
  `EXPORT_MAX_ENTRIES` (10,000; the toast says when there were more). Only the attributes of the
  directory's form, never passwords. CSV: a `dn` column, then one column per field; several
  values in one cell separated by `|` (`\|` and `\\` inside a value). Cells a spreadsheet would
  run as a formula (`=`, `+`, `-` or `@` first, also after leading spaces, tabs or line breaks, or a
  tab or CR first) get a leading `'`, which an import removes again. So does such text after a
  `;`, a tab or a line break inside a value, also behind a double quote there: a spreadsheet whose
  list separator is the semicolon, or one that takes the file for tab-separated, starts a cell
  there. The `dn` column is written and read the same way. An apostrophe is removed only before
  such text, and what the portal exported imports unchanged; in a file from elsewhere, or one an
  earlier release exported, a value that really holds `'=` at its start or after a `;`, a tab or
  a line break is read without that apostrophe. Audited as
  `data.exported`. A group's page exports its members (CSV or LDIF). Both downloads are `POST`
  requests with the `X-DSP-Request` header (`/api/directories/{id}/export` and
  `/api/directories/{id}/members/export`, parameters in the query string), so a link, image or
  form on another site can't start an audited export.
- **Import** (users with write access): *Import* takes a CSV in the export's layout (a `dn` column
  is optional: without it, entries are named by the form's naming attribute in the first create
  container) or LDIF entries (`changetype: add` too; modify, delete and moddn records are
  refused, and so is any file with `:<` on a line other than a comment, as in a value given as a
  URL (`attr:< file:///…`, `http://…`, also in a `control:` line), which would make the server read
  a file or fetch a URL, and any line starting with a tab; give a value that contains `:<`
  base64-encoded, `attr:: …`). *Check file* runs every row without writing and shows what would be created,
  updated, left unchanged or refused, with the field messages; *Import* then writes. Existing
  entries get the values given (an empty cell leaves an attribute alone); others are created;
  binary attributes (`jpegPhoto`, `userCertificate`, `userSMIMECertificate`, `cACertificate`, ...)
  are read and written as base64 in CSV and on forms, and as their bytes in LDIF (a value that is
  not base64 is refused);
  the import can be limited to only creating or only updating. Each entry goes through the same
  permission checks, namespace, form validation and audit (`entry.create`, `entry.update`) as the
  entry form; the import itself is audited as `data.imported`. Each entry's event names the request
  the import came from (address, user agent, request id and session), as the form's does, also when
  the import runs as a background task. An import with rows that failed is recorded with severity
  `warning` and the reason *N of M rows failed*; its outcome stays `success`, since the other rows
  were written. An import that is cancelled, times out or fails part-way is recorded too, with
  `details.stopped`, `details.tried` and the reason *Stopped (why) after N of M rows*. After 5
  rows in a row the directory gave no answer for, the import gives up: the rows left are
  reported as *Not tried*. In LDIF, two values for a field that takes one are refused. Limits: `IMPORT_MAX_BYTES` (5 MiB;
  raise the web tier's `MAX_BODY_SIZE` with it) and `IMPORT_MAX_ROWS` (5,000). A file over either
  size limit is refused with 413 and a message that names the setting, whichever tier refused it.
  A long import runs as a background task.
- **Bulk membership**: on an entry with a member field, *Change members in bulk* adds and removes
  many members (one per line) in one audited change, up to `BULK_MAX_MEMBERS` (5,000). Sent as
  value-level adds and deletes with the permissive modify control (never a replace of the list),
  so another change made at the same time is kept, and so is an Active Directory group of more
  than 1,500 members, whose members come back in ranges. The same applies to the API. Saving a
  group in the entry form, an API update and an import row also change member, uniqueMember and
  memberUid by their difference (value-level adds and deletes), and refuse (409 `ranged_values`)
  to edit a member list the directory returned in ranges, which only the bulk change can add to
  or remove from. Reading and exporting the members of such a group reads every range.
- **Sorting and paging the list view.** A directory that offers server-side sort and the virtual
  list view (`LIST_SERVER_SORT`) sorts the whole search and returns only the page shown, so every
  page of a large directory can be reached and the count covers every match. Otherwise, or when the
  directory refuses to sort a search (an attribute it has no ordering for, a search larger than it
  sorts, an account it doesn't let use the controls; the refusal is remembered for 10 minutes), the
  portal reads the sort attribute of up to `LIST_SORT_MAX_ENTRIES` matches (10,000), sorts them,
  and reads the entries of the page. Pages after the first keep that order for up to 60 seconds,
  per search and sort (shared by everyone who may read that definition: the order holds only
  DNs, and each page's entries are read for the person asking), and show their entries as they
  are now; a change made through
  the portal to that directory, or page 1, reads the order again. With more matches the list shows
  "10,000+ entries" and says that it holds the first 10,000 the directory returned, sorted among
  themselves. When the portal sorts, values are compared without regard to case and spacing, and
  entries without a value come last in both directions; a directory that sorts uses the
  attribute's ordering rule and places such entries by its own rule. A list sorts only on an
  attribute it shows or its form holds (any other sorts by the title attribute). A search whose
  base entry matches it too (a subtree definition whose base is itself such an entry) is always
  sorted by the portal. `ens_dsp_entry_list_pages_total{sorted}` counts pages sorted by the
  `directory` and by the `portal`. OpenLDAP (with the `sssvlv` overlay) has no ordering rule for
  `cn`, `sn`, `uid`, `mail`, `title` and the other usual person attributes in its standard schema,
  so it sorts only on such attributes as timestamps and `entryUUID`, and the portal sorts the rest.
  OpenLDAP also keeps each sorted list on its connection until the connection closes and holds only
  a few at a time for all its clients (`sssvlv-max`, half its threads by default): the portal closes
  a connection after a directory-sorted page whose answer carries a context ID, so it holds none,
  and when the directory answers that it is busy, the portal sorts that search itself for a minute.
- Not yet (Wave 4): import as an unattended scheduled job, LDIF modify and delete records,
  multi-select bulk edit and delete in the list, and clearing attributes by import.

### Accessibility
The web client is checked against WCAG 2.1 A and AA with axe-core in CI (`accessibility` job:
23 pages and 3 dialogs, light and dark colour schemes, plus keyboard checks); a serious or
critical violation fails the build. See the [self-audit](docs/accessibility/wcag-2.1-aa-self-audit.md)
and the [draft VPAT 2.5](docs/accessibility/vpat-2.5-draft.md) (a self-assessment for ENS to
review before publication). Run it locally with `npm run build -w web && npm run test:a11y -w web`
(starts the API from its test classes with the demo directory, and `vite preview`). That API keeps
its data in a new temporary directory each run, not in `backend/data`, unless `DATA_DIR` names one.

### Audit logging
*Administration → Audit log* (`/admin/audit`, administrators only: `ROLE_ADMIN`)

Every write goes to the directory as the portal's service account, so the directory's own logs
can't say who made a change. The portal keeps a complete, tamper-evident audit trail in the
format shared by all ENS products, **`ens-audit/1`** (one JSON object per event; field reference
and SIEM setup on the docs site page [Audit logging](https://github.com/winllc/ens-apps-documentation/blob/master/docs/audit-logging.md)), and can deliver it to
Splunk or any SIEM.

**What is recorded** (action ids are stable; the portal's original ids are kept):

| Category | Actions |
|---|---|
| authentication | `auth.login` (success or failure; `details.method` `password` or `x509`, the attempted user name or certificate subject, serial and issuer, and the reason on failure; attempts `LOGIN_RATE_LIMIT_PER_MINUTE` refused are one failure per network block and minute, with `details.count`; for single sign-on `details.method` is `oidc` or `saml` with `details.reasonCode`, and a refusal before any identity was asserted (a return that matches no sign-on of that browser, a response that can't be read, the banner not acknowledged, the per-address limit `busy`) is likewise one event per network block, method and reason code a minute, then a count), `auth.logout`, `auth.lockout` (`LOGIN_MAX_FAILURES` failures within `LOGIN_LOCKOUT_WINDOW`, by default 8 in 15 minutes; severity alert), `auth.session-expired` (reason `idle`, `absolute`, `concurrent`, `account-removed` or `account-disabled`, see [Sessions](#sessions)), `auth.consent-acknowledged` (see [Notice and consent banner](#notice-and-consent-banner)), `auth.password-changed` / `auth.password-reset` (a password attribute changed through *My profile* / by an administrator) |
| authorization | `access.denied` for every 403: role refused, `license_required`, `license_read_only`, `feature_not_licensed`, CSRF header missing, the portal's own permission checks (method, path, reason code). Identical denials within 60 s are folded into one more event with `details.count`: for a signed-in user, the same path and reason, for the user's first 8 paths of a reason in the minute; the paths after those share one event (`details.anyPath`); for anonymous requests, the same reason from the same network block (`details.network`, the /24 or /64) whatever the path. An event that stands for several paths has a sample in `details.paths` and `details.distinctPaths`. One IPv6 site (/48) has at most 16 of its /64 blocks recorded apart in a minute and one provider allocation (/32) at most 64; the blocks after those are folded into the /48, then the /32, which `details.network` then names, with a sample of the blocks in `details.networks` and `details.distinctNetworks`. The refused sign-ins below are folded the same way |
| account | `grant.save`, `grant.revoke`: permissions on directories for users and groups |
| data | `entry.create`, `entry.update`, `entry.self_update`, `entry.delete` (each changed attribute as `<attribute>.old` / `.new`; a delete keeps every attribute the entry held, on its form or not, with secrets as `[redacted]` and binary values such as `jpegPhoto` in base64; a rename records `previousDn`; an update whose rename the directory refused after its other changes were made is recorded as what was done, with `partial`; like every detail, each attribute's values are cut at 1,000 characters), `form.*`, `definition.*`, `schema.import`, `schema.attribute_type.*`, `schema.object_class.*`, `analysis.export` and `data.exported` (findings CSV, schema export) |
| configuration | `dashboard.*`, `analysis.create` / `update` / `delete` |
| license | `license.installed`, `license.rejected` (with the reason), `license.mode-changed` (old and new mode; checked at startup, every minute and after an upload), `license.clock-reset` (the recorded and the new time). Older history keeps the original `license.install` |
| system | `system.started` (version), `system.stopped`, `job.completed` / `job.failed` (the retention job) |
| audit | `audit.exported`, `audit.verified`, `audit.token-created`, `audit.token-revoked`, `audit.pruned`, `audit.retention-blocked`, `audit.delivery-failed`, `audit.delivery-recovered` |

Each event says who (`actor`: user name, display name, roles; `details.actorDn` and
`authMethod`; `anonymous` with the attempted name for a failed sign-in), from where
(`source.ip` as the API sees it, honouring `SERVER_FORWARD_HEADERS_STRATEGY`, and the user agent), what
(`target`), the outcome (`success`, `failure`, `denied`) and a severity (`info`, `notice` for
permission, configuration, form/definition/schema and license changes, `warning` for failures
and denials, `alert` for lockouts, a broken chain and failing delivery), plus a request id and a
hash of the session id. Requests that fail validation are not recorded (nothing was attempted),
nor is a save that changes nothing.

- **Secrets are never recorded**: password attributes (`userPassword`, `unicodePwd`, …), tokens,
  keys, license text, session ids, one-time codes and PINs are written as `[redacted]`.
- **The store** is the monthly files `audit-YYYY-MM.jsonl` in `AUDIT_DIR` (default
  `$DATA_DIR/audit`; the `portal-data` volume in Docker), one hash-chained line per event,
  appended and synced in the request that caused it. Writers are serialized by a single
  synchronized writer in the API process, so **run one API instance per data directory**: two
  instances writing the same files would fork the chain (the same applies to sessions and
  background tasks). If an event can't be stored, sign-ins and permission, configuration,
  license and token changes are refused (503); other events log an error. Directory changes
  (create, update, rename, delete) check first that the store is writable, with at least 1 MB
  free, and are refused (503) rather than made unaudited when it is not.
- **Upgrading** from the portal's earlier audit format: at the first start the original
  `audit-YYYY-MM.jsonl` files are moved unchanged to `audit/legacy/` (still readable as they
  were) and their events are appended to the new store in time order, keeping time and id, with
  new seq numbers and hashes and `details.migrated=true`; `audit/legacy/MIGRATED` records it.
- **The page** searches all retained history, newest first and paged, by time range, category,
  action, outcome, severity, actor, target, source IP and free text (over the JSON); a search
  reads at most `ENS_AUDIT_QUERY_MAX_SCAN` events (default 2,000,000) or for 20 seconds, and
  says when it stopped. A search that stopped offers **Search further back** (on the last page
  of the matches found so far), which continues
  below the last event it read, so events however old can be reached (API: the page has
  `continueBefore`; pass it as `beforeSeq` with the same filters. `beforeSeq` alone lists the
  events before that seq). With a time range, the file store skips events outside it without
  parsing them. The page counts matches only up to ten pages past the one shown ("550+
  events"); API clients get that with `exactTotal=false` on `GET /api/admin/audit` (the page then
  has `totalExact: false`), and an exact count without it, as before. Two searches or exports
  run at once per instance; a third waits up to 5 seconds, then gets 429. The page then asks
  again by itself twice (1.5 s and 3 s later) before it says so and offers **Try again**. A
  search the page has moved on from (a filter changed while it ran) is ended: the page sends an
  id of its browser tab with each search (`X-DSP-Search-Scope`), and a newer search with the same
  id and user replaces the older one, which stops reading, frees its place and is answered 409
  `superseded`. API clients that send no such header are never replaced. Typing in a text filter
  starts a search half a second after the last keystroke. One integrity check
  runs at a time (409 while one runs). Retention pruning no longer holds up audited actions:
  they wait only for the moment the pruned files are swapped in.
  A row opens every field, the JSON, seq and hash. An entry's **History** button opens the page
  filtered to that entry, including events from before a rename (the renames are read once and
  then only the new ones; if they could not all be read in time the page says so, and
  `renamesIncomplete` is true). **Export** writes the current
  filter (up to 100,000 events) as CSV or NDJSON (`audit.exported`). An export cut short (by
  that number, by `ENS_AUDIT_QUERY_MAX_SCAN` or by the search time limit) is delivered as
  `audit-<date>-partial.<format>` with the header `X-Audit-Truncated: true`; its event has
  `details.truncated` and the severity `warning`, and the page says how to narrow the search. **Verify integrity**
  recomputes the chain: intact, or the first broken seq; after pruning, the first retained
  event is the anchor, and it must be the event right after the last one retention deleted
  (recorded in `audit-pruned` next to the files, or in the shared database), chained to its
  hash, so events deleted by other means are reported. **Delivery** shows each output's
  state, and **API tokens** manages the pull API's tokens. The page and its API work whatever
  the license says.

**Settings** (environment; `ens.audit.*` Spring properties):

| Variable | Default | Meaning |
|---|---|---|
| `ENS_AUDIT_STDOUT` | `true` | each event as one raw JSON line on stdout (logger `ens.audit`, its own appender, no log prefix) |
| `ENS_AUDIT_FILE` | empty (off) | also a rolling file, e.g. `/var/log/ens/directory-portal/audit.jsonl` (rolled daily and at 100 MB). `{host}` in the path is replaced with the host (pod) name: instances that share the directory need a file each, e.g. `audit-{host}.jsonl` |
| `ENS_AUDIT_FILE_KEEP` | `30` | days of rolled files kept |
| `ENS_AUDIT_RETENTION_DAYS` | `0` (keep forever) | a daily job deletes older events that every enabled output has delivered, never the newest, and records `audit.pruned`. An event stamped later than events recorded after it (a clock that was ahead) is deleted with them. When events older than the period have to stay, because an output has not delivered them or a long run of events carries later times, it records `audit.retention-blocked` |
| `ENS_AUDIT_SPLUNK_URL` | empty (off) | Splunk HTTP Event Collector, e.g. `https://splunk.example:8088` |
| `ENS_AUDIT_SPLUNK_TOKEN` / `ENS_AUDIT_SPLUNK_TOKEN_FILE` | | the HEC token, or a file holding it (never logged) |
| `ENS_AUDIT_SPLUNK_INDEX` | empty | optional index |
| `ENS_AUDIT_SPLUNK_SOURCETYPE` | `ens:audit` | |
| `ENS_AUDIT_SPLUNK_INSECURE` | `false` | skip the HEC certificate check (test setups only; warned at startup). Otherwise the JVM trust store applies |
| `ENS_AUDIT_SYSLOG_HOST` | empty (off) | syslog receiver |
| `ENS_AUDIT_SYSLOG_PORT` | `514` (udp, tcp), `6514` (tls) | |
| `ENS_AUDIT_SYSLOG_PROTOCOL` | `tcp` | `udp`, `tcp` or `tls` (octet-counting framing on tcp and tls) |
| `ENS_AUDIT_SYSLOG_FACILITY` | `local0` | RFC 5424 messages: APP-NAME `directory-portal`, MSGID the action, severity from the event, the JSON line as the message |
| `ENS_AUDIT_QUERY_MAX_SCAN` | `2000000` | most events one search or export reads |

Splunk HEC and syslog are delivered in the background from the store, by a cursor kept in
`audit-state.json` next to it: at least once (Splunk can de-duplicate on `id`), retried with
backoff up to 5 minutes, never slowing requests. An output failing for over 15 minutes records
`audit.delivery-failed` (alert), then `audit.delivery-recovered`. The API logs one line per
output at startup. The rename of the log category from `audit` to `ens.audit` keeps routing
working: the lines go to stdout (and the file) as before, now without the log prefix; set
`LOGGING_LEVEL_ENS_AUDIT=OFF` (instead of `LOGGING_LEVEL_AUDIT`) to silence them.

Stdout and `ENS_AUDIT_FILE` are written in event order on their own thread once an event is
stored, so a slow reader of the container's stdout no longer slows the request that recorded it.
When 10,000 lines are waiting, further lines are dropped from those two outputs only, counted by
`ens_audit_output_dropped_total` and logged as an error at most once a minute; the store, and
Splunk and syslog delivery from it, keep every event. At shutdown the API waits up to 5 seconds for
the waiting lines. **Delivery** on the audit page shows, for stdout and the file, how many lines
wait (`backlog`) and how many were dropped since the server started (`dropped`, with the time of
the last one), and the readiness details of `auditLog` carry `outputDropped`; the server stays
ready, since the events are stored.

A batch to Splunk HEC must be sent and answered within twice the forwarder's time-out, however
slowly the collector reads or answers; past that it fails and is retried. Only the first 8 KB of
an answer are read. A token with white space or control characters (a file with two lines, say)
is not used: the output logs an error and fails its batches (shown under **Delivery**) until the
token is one value, and the token itself is never logged.

In file mode, an event whose write fails is cut off the file again so the chain stays whole. If
that cut fails too, the store refuses further events (and with them audited requests, 503) until
the cut works, instead of appending after a half-written line.

Syslog over `tcp` and `tls` has no delivery acknowledgement, so it is best effort. Before each
batch the forwarder checks that the collector has not closed the connection, and it opens a new
one after 30 seconds unused; when a connection turns out broken, the batch last written on it is
sent again (a collector restart can repeat up to one batch). A batch the collector does not take
within 10 seconds fails and is retried. Where no event may be missing, use HEC or the pull API.

**Getting it into Splunk** (any one of):

1. **HEC**: create an HEC token (sourcetype `ens:audit`) and set `ENS_AUDIT_SPLUNK_URL` and
   `ENS_AUDIT_SPLUNK_TOKEN` (and `ENS_AUDIT_SPLUNK_INDEX`).
2. **Universal Forwarder**: tail the file (`ENS_AUDIT_FILE`; the compose files mount the
   `ens-audit` volume at `/var/log/ens`) or the container's Docker logs, with
   `sourcetype=ens:audit` and JSON extraction, e.g. `[monitor:///var/log/ens/directory-portal/audit*.jsonl]`
   with `sourcetype = ens:audit`.
3. **Pull API**: create a token under *Audit log → API tokens* (shown once; stored only as
   SHA-256), then poll
   `curl -H "Authorization: Bearer ensat_…" "https://portal.example/api/audit/events?after=<last seq>&limit=500"`.
   It returns NDJSON in seq order (or `{"events": […], "next": <seq>}` with
   `Accept: application/json`); pass the last seq back as `after`. Retention doesn't wait for
   pull clients: when it removed events after the cursor before they were read, the answer carries
   `X-Audit-Pruned-Through: <seq>` (the events after `after` through that seq are gone; the body is
   as usual) and the API logs a warning. Only `GET /api/audit/events` is served on this path
   without a session; anything else under `/api/audit/` is refused (403). Tokens only read the audit
   trail, need no session or CSRF header, work while the portal is unlicensed or read-only, and
   record their last use instead of auditing each pull. A token expires (90 days by default, at
   most `API_TOKEN_MAX_DAYS`; tokens made before expiry dates existed expire 90 days after the
   upgrade), and only an administrator by the directory (`ADMIN_USERS` / `ADMIN_GROUPS`, not a
   sign-on provider's groups) can create one. Each pull checks, at most once a minute, that its
   creator still is one: once they are not (or their account is gone, disabled or locked), pulls
   get 401; while the directory can't be read, 503 (keep the cursor and retry).

### X.509 client-certificate sign-in
Users can sign in with a client certificate (smart cards such as CAC/PIV, or any PKI-issued user
certificate), alongside or instead of passwords. Set `X509_ENABLED=true` and choose where the
certificate comes from:

- **The web proxy terminates mutual TLS** (`X509_SOURCE=header`, recommended). Browsers connect
  to the web tier, so this is how certificate sign-in works with the separate web and API
  services. The proxy verifies the certificate and forwards it in `X509_HEADER`. The formats
  understood are PEM, URL-encoded PEM (nginx `$ssl_client_escaped_cert`, AWS ALB), base64 DER and
  Envoy `x-forwarded-client-cert`. The header is **refused unless the connecting peer is in
  `X509_TRUSTED_PROXIES` and the request carries the proxy secret**: the proxy sends
  `X-DSP-Proxy-Secret` with every request, with the value of `X509_PROXY_SECRET_FILE` (preferred)
  or `X509_PROXY_SECRET` (at least 32 characters, e.g. `openssl rand -hex 32`; the same value for
  the API and the web tier). An address alone is not enough: other pods or local processes can
  share it, and the header carries no proof that the sender holds the certificate's key. The
  address check uses the actual connection, never `X-Forwarded-For`, so use
  `SERVER_FORWARD_HEADERS_STRATEGY=framework` or `none`, not `native`. The proxy must overwrite any
  incoming copy of the certificate header and of `X-DSP-Proxy-Secret`; the bundled nginx configs
  always do, and forward the certificate only to the sign-in endpoints (`/api/auth/x509`,
  `/api/auth/me`). `X509_TRUSTED_CA_FILE` is required too, so that the API validates the chain
  itself. **The API refuses to start in header mode without the proxy secret or the CA file.**
  Refused headers are logged (WARN) and audited (`auth.login` failure with
  `details.reasonCode=untrusted_certificate_header` and the connecting `peerAddress`).

  The web image reads the secret from the same `X509_PROXY_SECRET_FILE` / `X509_PROXY_SECRET`.
  It removes `X-SSL-Client-Cert` and `X509_HEADER` from client requests on plain HTTP, unless a
  TLS-terminating proxy in front of it verifies client certificates and always sets
  `X509_HEADER` itself (edge termination, `X509_EDGE_TERMINATION=true` on the web container;
  then nothing else may reach the web tier). The release packages and the Helm chart generate
  and wire the secret.

  The web image's `templates-mtls` nginx config does this: HTTPS with `ssl_verify_client
  optional`, so password sign-in keeps working. The release package turns it on with
  `./install.sh --https` (`docker-compose.mtls.yml`, certificates in `./certs`); the Helm chart
  with `tls.enabled` and `x509.enabled` (TLS passthrough to the web pod; the chart README also
  covers edge termination at the ingress, with `x509.header`). nginx runs unprivileged (uid 1001,
  group 0), so `server.key` must be readable by that user or group (for example
  `chgrp 0 server.key && chmod 0640 server.key`). To try it from the source tree (development):
  ```bash
  scripts/generate-dev-certs.sh certs          # throw-away CA, server cert, admin/alice/bob .p12 (password: password), proxy secret
  docker compose -f docker-compose.yml -f docker-compose.mtls.yml up --build
  # import certs/alice.p12 into the browser, open https://localhost:8443, "Sign in with certificate"
  ```
- **The API terminates mutual TLS itself** (`X509_SOURCE=servlet`, `mtls` Spring profile with
  `TLS_CERT_FILE`, `TLS_KEY_FILE`, `TLS_CLIENT_CA_FILE`). Tomcat requests a client certificate
  (`client-auth: want`) and verifies it against `TLS_CLIENT_CA_FILE`. Use this when clients
  connect to the API directly, for example scripts or another service. A browser only goes
  through it if the web tier passes TLS straight through to the API.

Every certificate is checked before it is accepted:
- It must be within its validity period.
- It must be allowed for TLS client authentication (extended/key usage).
- When `ENS_X509_ALLOWED_ISSUERS` is set, its issuer must be one of those DNs, even if another
  trusted CA chains to it.
- When `X509_TRUSTED_CA_FILE` is set, it must chain to one of those CAs, and it must not be
  revoked (`ENS_X509_REVOCATION`).

**Revocation checking** (CAC/PIV; DISA STIG requires it, so the API logs a warning at startup when
certificate sign-in is on with `ENS_X509_REVOCATION=off`):

| variable | default | meaning |
|---|---|---|
| `ENS_X509_REVOCATION` | `ocsp-then-crl` | `off`, `ocsp`, `crl` or `ocsp-then-crl` (CRLs when OCSP gives no answer). A mode you set needs `X509_TRUSTED_CA_FILE`: the API does not start without it. `X509_CHECK_REVOCATION=true`, the older setting, means `ocsp-then-crl` failing closed while this is unset or `off` |
| `ENS_X509_OCSP_RESPONDER_URL` | | ask this responder instead of the certificate's AIA one, e.g. a local OCSP relay on an air-gapped network |
| `ENS_X509_CRL_DIR` | | a directory of CRL files (DER or PEM), read again when they change: the air-gapped option. With it set, CRL distribution points are **not** fetched |
| `ENS_X509_REVOCATION_FAIL` | `open` while `ENS_X509_REVOCATION` is unset, otherwise `closed` | `closed`: when the status can't be determined, refuse; `open`: allow and log a warning |
| `ENS_X509_REVOCATION_CACHE` | `10m` | how long a good or revoked answer is kept, per issuer and serial (an undetermined one: 60 s, or this when shorter; `0` keeps none) |
| `ENS_X509_REVOCATION_ALLOWED_HOSTS` | | host names (or IP addresses) of certificates' OCSP responders and CRL distribution points that may be loopback addresses, separated by `;`. `ENS_X509_OCSP_RESPONDER_URL` always may |
| `ENS_X509_ALLOWED_ISSUERS` | | issuer DNs separated by `;` (DNs contain commas); certificates from other issuers are refused |

The checks are configured per sign-in (the JDK's PKIX validator with its own revocation checker;
no global JDK security setting is changed). OCSP responses must be signed by the issuing CA or a
responder it delegated to; CRLs by the issuing CA. The API fetches OCSP responses and CRLs itself:
http or https only (and only https/http redirects, at most 3), 5 s to connect, 10 s to read, OCSP
responses up to 1 MB and CRLs up to 32 MB, never to link-local, multicast or cloud-metadata
addresses; LDAP distribution points are skipped. A host name is looked up once and the connection
goes to the address checked; redirects stay on the same host. A certificate's responder or
distribution point may be a private address but not a loopback one, unless its host is in
`ENS_X509_REVOCATION_ALLOWED_HOSTS`. Fetched CRLs are reused until their next update (at most a
day). A check gives up after 15 s; sign-ins with the same certificate wait for one check, and
certificates with the same distribution point for one download; at most 4 fetches run at once,
and a responder or distribution point that did not answer is not asked again for 30 s. A proxy
the JVM is told about (`-Dhttp.proxyHost`, `-Dhttps.proxyHost` in `JAVA_TOOL_OPTIONS`) is used. A refusal is audited as an `auth.login` failure with the reason
`certificate revoked` or `revocation unknown` (`details.reasonCode` `certificate_revoked` /
`revocation_unknown`).

**The default is a live check that soft-fails.** With neither `ENS_X509_REVOCATION` nor
`ENS_X509_REVOCATION_FAIL` given (or both empty), every certificate is checked over OCSP and then
its CRL. One found revoked is refused and audited. One that no responder or CRL answers for (the
network is closed, the responder is down, the certificate names neither) signs in, and a warning
naming it is logged: `Allowing client certificate … although no OCSP responder or CRL answered for
it (soft-fail; …)`. A warning at startup says the check is soft-fail and how to change it:
- DISA STIG expects fail-closed: set `ENS_X509_REVOCATION_FAIL=closed` once the responders or
  `ENS_X509_CRL_DIR` answer reliably.
- On an air-gapped network, `ENS_X509_CRL_DIR` (or an `ENS_X509_OCSP_RESPONDER_URL` relay) gives the
  check something to answer with, and saves each sign-in waiting on fetches that cannot succeed.
- `ENS_X509_REVOCATION=off` still turns the check off, with the startup warning above.
- Choosing a mode yourself (`ocsp`, `crl` or `ocsp-then-crl`) keeps `closed` as the failure
  behaviour, as in earlier releases; so does `X509_CHECK_REVOCATION=true`.
- The default check verifies answers against `X509_TRUSTED_CA_FILE` (with the `mtls` profile,
  `TLS_CLIENT_CA_FILE`). Without it the API still starts, with a warning, and every certificate
  signs in unchecked, with a warning; set it, or set `ENS_X509_REVOCATION=off`.
- Upgrading: a `.env` that sets `ENS_X509_REVOCATION=off` (the earlier package template did) keeps
  the check off; clear the value to get the default.

It is then mapped to exactly one directory user:

| `X509_MAPPING` | how the user is found |
|---|---|
| `filter` (default) | `X509_USER_FILTER` with placeholders `{{cn}}`, `{{uid}}`, `{{email}}` (rfc822 SAN, else the emailAddress attribute), `{{upn}}` (the SAN otherName UserPrincipalName, OID 1.3.6.1.4.1.311.20.2.3, on CAC/PIV cards), `{{edipi}}` (the DoD EDIPI: the digits of a UPN `1234567890@mil`, else the trailing `.1234567890` of a CN `LAST.FIRST.MI.1234567890`), `{{uuid}}` (from a SAN URI `urn:uuid:…`, the PIV FASC-N UUID, without the `urn:uuid:` prefix), `{{subject}}`, `{{serial}}`. The other ENS applications' form `{upn}` (single braces) works too. Values are filter-escaped; a filter matching no entry or more than one signs nobody in. Examples: `(uid={{cn}})`, `(mail={email})`, `(userPrincipalName={upn})`, `(employeeID={edipi})` |
| `subject-dn` | the certificate subject DN is the user's entry DN (it must also match the user filter's shape) |

Options:
- `X509_REQUIRE_CERTIFICATE_MATCH=true` also requires the presented certificate to be published
  in the user's `userCertificate` attribute. Certificates that aren't registered on the account
  are then refused.
- `X509_AUTO_LOGIN=true` signs users in as soon as their browser presents a valid certificate.
  After an explicit sign-out, automatic sign-in stays off until the user clicks "Sign in with
  certificate". Only the portal's own page signs in this way (its requests carry
  `X-DSP-Request`, or the browser says `Sec-Fetch-Site: same-origin`): another site's page
  can't start a session, which could also end the user's own under `ENS_SESSION_MAX_PER_USER`.
- `PASSWORD_LOGIN_ENABLED=false` makes the portal certificate-only.

Certificate sign-ins and rejections are logged with the certificate subject, serial and issuer.
Group membership, admin status and permissions work exactly as they do for password sign-ins.

> With TLS 1.3, Java cannot request a client certificate after the handshake. The certificate
> must be presented when the connection is established, which is how `client-auth: want`
> works. Tomcat logs a warning about this at startup.

### Single sign-on (OpenID Connect, SAML 2.0)
Users can sign in through the organization's identity provider. Each protocol is **off until
configured**; password and certificate sign-in work as before alongside it (`PASSWORD_LOGIN_ENABLED=false`
leaves only single sign-on and certificates). The login page shows one button per configured
provider.

How a sign-in is mapped: the provider asserts an identity (an OIDC claim, or a SAML attribute or
the NameID). `SSO_*_USER_FILTER`, with `{{value}}` replaced by that identity (filter-escaped), must
match **exactly one** directory entry; none or several refuses the sign-in. Groups, administrator
status (`ADMIN_USERS`, `ADMIN_GROUPS`) and permissions then come from the directory, exactly as for
password sign-in, and are read again every `GROUP_REFRESH_INTERVAL`. The provider's own groups
make a user an administrator **only** when one of them is listed in `SSO_*_ADMIN_GROUPS`
(`;`-separated, compared case-insensitively); nothing else the provider asserts grants a role.

| variable | default | |
|---|---|---|
| `PORTAL_PUBLIC_URL` | | the address users open, e.g. `https://portal.example.com`: redirect URI, SAML entity id and ACS are built from it, never from the request's `Host`. **Required for SAML** (unless `SSO_SAML_ENTITY_ID` is set), recommended for OIDC. Give the web tier `PUBLIC_HOST` (its host[:port]) too |
| `SSO_IDP_ADMIN_SESSION_LIFETIME` | `1h` | a session whose administrator rights come only from the provider's groups ends this long after sign-in (the provider is asked again then) |
| `SSO_START_LIMIT_PER_MINUTE` | `600` | sign-ons one client address may start per minute (across replicas with the shared database, else per API replica; the address as resolved with `SERVER_FORWARD_HEADERS_STRATEGY`). Each start keeps a sign-in request for 5 minutes; more are sent back to `/login?sso_error=busy` with `Retry-After`. The same number limits how often an address may return from the provider (the OIDC callback and the SAML assertion consumer, which anyone can send made-up answers to), counted apart from its starts; the limit is checked before the consent banner and before anything is looked up, and its refusals are audited, collapsed like the other refusals anyone can cause (see [Audit logging](#audit-logging)). IPv6 clients are counted by their /64. Behind a proxy in front of the web tier that is not in `WEB_TRUSTED_PROXIES`, every user has the proxy's address and all share this limit (a startup WARN while single sign-on is on and `WEB_TRUSTED_PROXIES` is unset) |
| `SSO_MAX_PENDING_REQUESTS` | `10000` | sign-in requests in flight kept at most, in memory or in the shared database (expired ones are deleted every minute). When full, the oldest request of the client address (IPv6: /64) holding the most is dropped to make room, so one client starting sign-ons in bulk displaces its own requests, not other users'. No start is refused for room |
| `SSO_OIDC_ISSUER_URI` | | the issuer; `https://` (http only for localhost). Its discovery document must name the same issuer |
| `SSO_OIDC_CLIENT_ID` | | with the issuer, turns OpenID Connect on |
| `SSO_OIDC_CLIENT_SECRET_FILE` / `SSO_OIDC_CLIENT_SECRET` | | the client secret (prefer the file); empty: a public client |
| `SSO_OIDC_SCOPES` | `openid profile email` | |
| `SSO_OIDC_USERNAME_CLAIM` | `preferred_username` (the release package's `env.template`: `sub`) | the claim mapped through the user filter; `email` is used only when `email_verified` is true. The API warns at startup when it is one a provider lets be changed (`preferred_username`, `email`, `upn`, `unique_name`, `name`, ...) |
| `SSO_OIDC_USER_FILTER` | `(&(objectClass=inetOrgPerson)(uid={{value}}))` | |
| `SSO_OIDC_GROUPS_CLAIM` / `SSO_OIDC_ADMIN_GROUPS` | `groups` / empty | provider groups that grant administrator |
| `SSO_OIDC_LABEL` | `Sign in with single sign-on` | button text |
| `SSO_OIDC_PROVIDER_LOGOUT` | `false` (new release-package `.env` and new Helm installs: `true`) | signing out of the portal also signs out at the provider (see *Signing out* below); a startup WARN while OIDC is on and this is `false` |
| `SSO_SAML_METADATA` | | the IdP's metadata: an `https://` URL or a file. Turns SAML on |
| `SSO_SAML_ENTITY_ID` | `https://<portal>/api/auth/sso/saml/metadata` | this service provider's entity id |
| `SSO_SAML_USERNAME_ATTRIBUTE` | empty: the NameID | the attribute mapped through the user filter |
| `SSO_SAML_USER_FILTER`, `SSO_SAML_GROUPS_ATTRIBUTE`, `SSO_SAML_ADMIN_GROUPS`, `SSO_SAML_LABEL` | as OIDC | |
| `SSO_SAML_CLOCK_SKEW` | `2m` | tolerated clock difference (at most `10m`) |
| `SSO_SAML_METADATA_REFRESH` | `1h` | how long the IdP's metadata (its signing certificates, endpoints) is used before it is read again; `0`: once, until the API restarts. A response whose signature fails also has it read again at once (at most once a minute), so a rolled IdP certificate is picked up without a restart. A failed read keeps the last good copy |
| `SSO_SAML_SIGNING_KEY_FILE` / `SSO_SAML_SIGNING_CERT_FILE` | | PKCS#8 PEM key and certificate, for IdPs that require signed AuthnRequests, and for single logout |
| `SSO_SAML_SINGLE_LOGOUT` | `false` (new release-package `.env` and new Helm installs: `true`) | SAML single logout when signing out (see *Signing out* below); needs the signing key and certificate |

**Choose an identity claim that can't be changed or reused.** The mapping is only as strong as the
claim: prefer an immutable one held in the directory, such as Entra ID's `oid` (stored in an
attribute such as `employeeID` or `msDS-cloudExtensionAttribute1`), Okta's `sub`, or AD FS's
`ImmutableID`/objectGUID-derived claims, over `preferred_username`, UPNs or email addresses, which
can be renamed or handed to someone else. And restrict who may use the application at the
provider (Entra *Assignment required*, Okta assignments, AD FS access control policy), so that
only intended users can get an assertion for the portal at all. The API's default stays
`preferred_username` so that upgraded installations keep signing in; new release-package `.env`
files get `sub`, and the API logs a WARN at startup for a claim that can be changed.

**Moving to an immutable claim.** 1. Put each user's immutable id into a directory attribute the
service account can read (Entra ID `oid`: e.g. `employeeID` or `msDS-cloudExtensionAttribute1`
through Entra Connect / Cloud Sync; Okta `sub`: an attribute written by your provisioning). 2. Check
one user: the attribute holds exactly the value the provider sends (decode an ID token, or read
the claim in the provider's token preview). 3. Set `SSO_OIDC_USERNAME_CLAIM` (`oid`, `sub`) and
`SSO_OIDC_USER_FILTER` to search that attribute, e.g.
`(&(objectClass=user)(employeeID={{value}}))`, and restart (Helm: `sso.oidc.usernameClaim` and
`.userFilter`). Signed-in sessions are not affected; users without the attribute get
`sso_error=no_account` until it is filled in, so fill it for everyone first. The startup WARN
goes away.

Endpoints to register with the provider (`<portal>` is `PORTAL_PUBLIC_URL`):

| | |
|---|---|
| OIDC redirect URI | `https://<portal>/api/auth/sso/callback/oidc` |
| SAML entity id and SP metadata | `https://<portal>/api/auth/sso/saml/metadata` |
| SAML assertion consumer service (HTTP-POST) | `https://<portal>/api/auth/sso/saml/acs/saml` |
| OIDC post-logout redirect URI (with `SSO_OIDC_PROVIDER_LOGOUT`) | `https://<portal>/login?signed_out` |
| SAML single logout service (HTTP-Redirect; with `SSO_SAML_SINGLE_LOGOUT`, listed in the SP metadata) | `https://<portal>/api/auth/sso/saml/logout` |

What is checked. OIDC: the authorization code flow with PKCE (S256, confidential clients too),
`state` and `nonce`; the ID token's signature against the provider's JWKS, its issuer, audience
(the client id) and expiry (60 seconds of clock skew). SAML: AuthnRequests go by HTTP-Redirect;
the response or every assertion must be signed with a key from the IdP's metadata; issuer,
audience (the entity id), recipient, `NotBefore`/`NotOnOrAfter` (with `SSO_SAML_CLOCK_SKEW`) and
`InResponseTo` (this browser's request) are checked; **IdP-initiated** (unsolicited) responses are
refused, and each assertion id is accepted only once (replay). Sign-in requests in flight are kept
on the server under a one-time handle in a short-lived `DSP_SSO` cookie, because the provider's
answer never carries the `SameSite=Strict` session cookie; SAML's cross-site POST needs that cookie
to be `SameSite=None; Secure`, so **SAML requires HTTPS** (set `ENS_COOKIE_SECURE=true` behind a
TLS proxy). The provider's tokens are not kept: the session holds only the portal user. The
notice-and-consent banner must be acknowledged before a sign-on starts. Every sign-on and refusal
is audited as `auth.login` with `method` `oidc` or `saml` (refusals with a `reasonCode`); the user
is sent back to `/login?sso_error=<code>` with a message. Administrator rights granted by `SSO_*_ADMIN_GROUPS` are not re-checked
with the provider during a session: such a session ends after `SSO_IDP_ADMIN_SESSION_LIFETIME`
(or the absolute timeout, if shorter), so a removal at the provider takes effect by then. Rights
from the directory are read again every `GROUP_REFRESH_INTERVAL` as usual. The web tier drops
`Forwarded`, `X-Forwarded-Prefix` and `X-Forwarded-Port` from clients and sends `PUBLIC_HOST` as
`X-Forwarded-Host` when set.

**Signing out.** Signing out of the portal always ends the portal's session first. Unless
configured, that is all, and the provider's session stays: the next sign-on on that browser needs
no password. `POST /api/auth/logout` answers `{ok, consentRequired}` and, when signing out at the
provider applies, `redirect`: the browser goes there next (a plain navigation, so the CSP's
`form-action 'self'` is not involved), and the provider sends it back to `/login?signed_out`.

- OpenID Connect, `SSO_OIDC_PROVIDER_LOGOUT=true`: RP-initiated logout at the provider's
  `end_session_endpoint` (from its discovery document; none, no redirect), with `client_id` and,
  when `PORTAL_PUBLIC_URL` is set, `post_logout_redirect_uri=<PORTAL_PUBLIC_URL>/login?signed_out`
  (register it at the provider: Entra ID *Redirect URIs*, Okta *Sign-out redirect URIs*,
  Keycloak *Valid post logout redirect URIs*). The portal keeps no token from the provider, so it sends `client_id` rather than
  `id_token_hint`: providers that require the hint (Okta) refuse the request; keep it `false`
  there.
- SAML, `SSO_SAML_SINGLE_LOGOUT=true` with `SSO_SAML_SIGNING_KEY_FILE` and
  `SSO_SAML_SIGNING_CERT_FILE` (Helm: `sso.saml.signing.existingSecret`): when the IdP's metadata
  offers a `SingleLogoutService` by HTTP-Redirect, the portal's SP metadata lists its own
  (`/api/auth/sso/saml/logout`) - give the IdP the metadata again - and signing out sends a signed
  `LogoutRequest` (HTTP-Redirect) naming the assertion's NameID and session indexes, which a SAML
  sign-in keeps in the session for it (identifiers only). The IdP's answer returns the browser to
  `/api/auth/sso/saml/logout`, which goes on to `/login?signed_out`. An IdP offering single logout
  by HTTP-POST first, or none, or a missing signing credential leaves signing out local (logged at
  startup or first use). IdP-initiated logout (another application signing the user out) is not
  acted upon: the portal's session then ends at its idle or absolute timeout.

**Microsoft Entra ID** (OIDC). App registrations > New registration; platform *Web*, redirect URI
as above. Certificates & secrets > new client secret. Token configuration > add the groups claim
(*Security groups*, emitted as *Group ID*) if administrators come from an Entra group. Then:
`SSO_OIDC_ISSUER_URI=https://login.microsoftonline.com/<tenant-id>/v2.0`,
`SSO_OIDC_CLIENT_ID=<application (client) id>`, the secret. Enterprise applications > the app >
Properties: *Assignment required* = Yes, then assign the users or groups. Map users by `oid`
(`SSO_OIDC_USERNAME_CLAIM=oid`, `SSO_OIDC_USER_FILTER=(&(objectClass=user)(employeeID={{value}}))`
when the object id is synced into that attribute); `preferred_username` with
`(&(objectClass=user)(userPrincipalName={{value}}))` works but follows renames;
`SSO_OIDC_ADMIN_GROUPS=<object id of the group>`. Users in more than 200 groups get no groups
claim (Entra's overage rule): give them administrator rights through `ADMIN_GROUPS` instead.

**Okta** (OIDC). Applications > Create App Integration > OIDC, *Web Application*; sign-in redirect
URI as above; assign the users. `SSO_OIDC_ISSUER_URI=https://<org>.okta.com/oauth2/default` (or
your custom authorization server), the client id and secret; assign the application only to the
users who should reach the portal. For administrator groups, add a
`groups` claim to the authorization server (filter, e.g. *Starts with* `portal-`) and list the
group names in `SSO_OIDC_ADMIN_GROUPS`. Map users by `sub` (the Okta user id, stored in a directory attribute) where you can;
`preferred_username` (the Okta login) or a verified `email`
(`SSO_OIDC_USERNAME_CLAIM=email`, `SSO_OIDC_USER_FILTER=(&(objectClass=inetOrgPerson)(mail={{value}}))`)
also work but follow renames.

**AD FS** (SAML, or OIDC on AD FS 2016+). SAML: AD FS Management > Relying Party Trusts > Add,
*Import data about the relying party published online*: `https://<portal>/api/auth/sso/saml/metadata`.
Claim issuance policy: *Send LDAP Attributes as Claims*, User-Principal-Name to *UPN* and
Token-Groups (unqualified names) to *Group*. Then
`SSO_SAML_METADATA=https://<adfs>/FederationMetadata/2007-06/FederationMetadata.xml`,
`SSO_SAML_USERNAME_ATTRIBUTE=http://schemas.xmlsoap.org/ws/2005/05/identity/claims/upn`,
`SSO_SAML_USER_FILTER=(&(objectClass=user)(userPrincipalName={{value}}))`, and for administrator
groups `SSO_SAML_GROUPS_ATTRIBUTE=http://schemas.xmlsoap.org/claims/Group` with
`SSO_SAML_ADMIN_GROUPS=Portal Admins`. AD FS signs assertions by default; if it requires signed
requests, give the SP a key (`SSO_SAML_SIGNING_*`) and re-import the metadata. OIDC on AD FS:
Application Groups > *Server application accessing a web API*;
`SSO_OIDC_ISSUER_URI=https://<adfs>/adfs`, `SSO_OIDC_USERNAME_CLAIM=upn`.

**Multi-factor authentication.** Password sign-in has no second factor of its own: time-based
one-time passwords (RFC 6238) for password sign-in are planned but not part of this release. For
MFA today, use single sign-on (the provider's MFA and conditional access apply) or certificate
sign-in (CAC/PIV), and set `PASSWORD_LOGIN_ENABLED=false`.

### High availability (several API instances)
By default the API is a single instance: sessions, the sign-in lockout and background tasks are
in its memory, and configuration and the audit store are files in `DATA_DIR`. To run several
API instances behind one web tier or load balancer, give them a shared **PostgreSQL** database:
version 15 or later, a version the PostgreSQL project still supports (the portal's tests run on
16; 13 and 14 work with it but no longer get security fixes from the project):

| variable | default | |
|---|---|---|
| `DSP_DATABASE_URL` | | `jdbc:postgresql://host:5432/dsp`; unset: no shared database (nothing changes) |
| `DSP_DATABASE_USERNAME` | | |
| `DSP_DATABASE_PASSWORD_FILE` / `DSP_DATABASE_PASSWORD` | | prefer the file |
| `DSP_DATABASE_POOL_SIZE` | `10` | connections per instance |
| `DSP_CONFIG_REFRESH` | `2s` | how soon an instance sees a configuration change made on another |
| `DSP_TOKEN_OUTAGE_LIMIT` | `5m` | how long an instance that cannot check the database goes on accepting API tokens and audit pull tokens from its own copy; after it, requests with a valid token get `503` (`code` `store_unavailable`, `Retry-After: 30`) until the database answers. A token revoked on another instance meanwhile works on the cut-off one for at most this long. `0`: no limit (as before). A limit under `1m` is raised to `1m` (a quiet instance checks every half minute, and a check on a slow database can take as long again); the API says so when it starts. Helm: `api.extraEnv` |
| `DSP_DATABASE_STATEMENT_TIMEOUT` | `30s` | longest a database statement may run before the database cancels it; a transaction left idle is ended after twice this, and the driver gives up on a database that stops answering 15 s after it. `0`: no limits (as before) |

Every database connection is opened with those limits and with TCP keepalives (idle 30 s, then
3 probes 10 s apart, and unacknowledged data abandoned after 60 s), set per session, so the server
also notices an instance that vanished: its locks, such as the one held by the instance that runs
the audit forwarders, are freed within about a minute and another instance takes over. Settings in
`DSP_DATABASE_URL` win (`socketTimeout`, `options=-c statement_timeout=...`). A connection held
by a request for more than 60 s is logged as a possible leak.

`DSP_DATABASE_URL` must reach PostgreSQL directly or through a pooler in **session** mode. The
session settings above and the locks an instance holds for as long as it is the one that runs
single-instance work belong to a database session; a pooler in transaction mode (PgBouncer's
`pool_mode = transaction`) hands each transaction to another session and drops both. The
instance holding that lock checks every few seconds that its session still does. When it does
not, it logs an `ERROR` (*no longer holds the cluster leadership lock*; it names the pooler
when the session behind the connection changed), stops the work and tries to take the lock
again, so behind such a pooler the work stops and starts with an `ERROR` each time.

Schema migrations run at start-up, by one instance at a time. A migration waits at most 30 s
for a lock another session holds (a long query on the table it changes, for example) and at
most 15 minutes for an answer from the database (`socketTimeout` in `DSP_DATABASE_URL`
overrides this); past either, the start fails with the reason and the instance is started
again by its supervisor. Use `sslmode=verify-full` (with
`sslrootcert`) for a database that is not on the same host: the API logs a warning at startup
otherwise.

PostgreSQL was chosen because the portal had no datastore of its own and the configuration and
audit chain must survive any one instance: a durable SQL store holds all shared state with one
piece of new infrastructure (the other ENS applications already run PostgreSQL), where Redis
would have needed a second store for the configuration and audit trail. The API creates and
upgrades its tables itself (Flyway, `backend/src/main/resources/db/migration`; the role needs
`CREATE` on its schema). With it:

- **Sessions** are Spring Session JDBC sessions (`spring_session`), with the same `DSP_SESSION`
  cookie, timeouts and per-user limit across instances. Idle timeouts are recorded by a job that
  one instance runs at a time.
- **The sign-in lockout** counts failures in `dsp_login_failure` (keys stored as SHA-256), so it
  holds whichever instance a request reaches.
- **Configuration** is a versioned document: a change locks it, applies to the latest version and
  writes the next, so changes made on different instances at once are applied one after the
  other, never lost; other instances read the new version within `DSP_CONFIG_REFRESH`. During a
  rolling upgrade, a change made on an instance still on the older release keeps the settings
  only the newer release knows (in the configuration, API tokens, webhooks, access requests and
  audit API tokens): what the older release doesn't read is written back as it was. A
  configuration stored by a newer release in a format the older one doesn't know is read but not
  changed there: configuration changes on the older instances fail (`409`, code
  `configuration_newer`) until they are upgraded.
- **API tokens and audit pull tokens** are checked against a copy each instance keeps and
  compares with the database every `DSP_CONFIG_REFRESH` while requests arrive (and every half
  minute when none do). An instance that cannot reach the database, or cannot get a connection,
  goes on with its copy for `DSP_TOKEN_OUTAGE_LIMIT` (default 5 minutes), so integrations keep
  working through a failover; after that it answers requests that carry a valid token with
  `503` until the database answers again, because a token revoked on another instance meanwhile
  would otherwise go on working there for as long as the outage lasts. While the database is
  away, a token's last use is not recorded. The configuration itself (grants, webhooks) stays in
  use from the copy for the length of an outage: nothing in it is a credential, and a change
  made elsewhere arrives when the database does.
- **The audit store** is one hash chain in `dsp_audit_event` (appends are serialized by a database
  lock), with the same lines and verification as the files. Audit API tokens and forwarder
  cursors are shared too. The Splunk and syslog forwarders run on one elected instance (another
  takes over within seconds when it stops); retention and the license-mode check run under a
  cluster lock (ShedLock).
- **Background tasks** run on the instance that started them; their progress and results are
  shared, so the task list, results, cancelling and dismissing work from any instance. Tasks of
  an instance that stops (an upgrade, a crash) are marked failed about 30 seconds later and no
  longer count against `JOBS_MAX_ACTIVE_PER_USER`.
- **Single sign-on** requests in flight and used SAML assertion ids are shared, so the provider's
  answer may reach any instance.
- **Per-address limits** (failed API tokens, single sign-on starts) are counted in
  `dsp_rate_limit` (Flyway V4), so a client gets the limit once, not once per instance.
- **Webhooks**: the webhooks (secrets encrypted with `DSP_SECRETS_KEY`, which every instance needs)
  and their outbox are shared; an entry change's deliveries are written in its audit event's
  transaction, so an instance stopping loses none.
- **Group access**: requests (`dsp_access_request`, Flyway V15) and the end dates of memberships
  (`dsp_group_membership_expiry`, Flyway V13) are shared. The jobs that expire requests and end
  memberships run under a cluster lock, and each request or membership is closed by one instance
  only. One open request per requester and group, and the limit of open requests per requester,
  hold whichever instances are asked at once.

  Releases before V15 kept every request in one shared document (`group-access-requests` in
  `dsp_document`), written whole on every change. The first start of V15 imports it into the table
  and deletes it. During a rolling upgrade, instances still on the older release therefore list no
  requests, and deciding one there fails (`404`); a request made there is imported by an upgraded
  instance the next time it reads the requests (it checks at most every `DSP_CONFIG_REFRESH`).
  After a rollback to an older release the requests stay in
  the table, unseen, until the newer release starts again; requests made meanwhile are imported then.

  The import never stops the portal from starting. A request the table cannot hold as it was
  stored (an id over 100 characters, a date that cannot be read) is left out, logged at `ERROR`
  with its id, and kept as it was in the shared document `group-access-requests-not-imported`
  (in `dsp_document`), for an administrator to look at; the others are imported. A U+0000
  character in a stored text, which PostgreSQL takes in no text column, is dropped and the request
  imported. If the import fails as a whole (the database, not a request), the document stays,
  the error is logged, the portal starts without those requests, and the import is tried again
  about once a minute.

- **The license state** (installation id, license, revisions seen) moves into the database
  (`ens_license_*`, ENS license library 1.2.0's database store): every instance has the same
  installation id and license, and an upload on the license screen reaches all of them. The first
  start imports the id, the revisions and the license from `ENS_LICENSE_STATE_DIR` and
  `ENS_LICENSE_FILE`, so licenses bound to this installation keep working; after that the license
  volume is not read. **Keep the license volume mounted for that first start.** If a database that
  was already in use (an earlier release) has no installation id yet and there is no
  `installation-id` file to import, the API refuses to start rather than make a new id, which would
  break bound licenses. The same applies, whatever the database's history, to an instance started
  with `ENS_LICENSE_EXPECT_INSTALLATION_ID=true` (the Helm chart sets it where the license volume
  is replaced by an empty directory): such an instance never makes the id, so run the first start
  with one replica. `ENS_LICENSE_ALLOW_NEW_INSTALLATION_ID=true` accepts a new id, only while the
  database holds no license state at all and with an ERROR in the log on every start: set it once,
  for an installation that never had a license, and remove it. A new database behind a new
  install just makes one id for all instances.
- With the license volume disabled (no `ENS_LICENSE_STATE_DIR` that persists) and the database
  on, the database is the only copy of the installation id: if it is rebuilt or restored without
  the `ens_license_*` tables, there is nothing to recover the id from and the installation gets a
  new one (licenses bound to the old id must be re-issued). Back up the database, or keep the
  license volume.
- After the move, the license volume holds the license state of that moment and is no longer
  updated: a license uploaded later is only in the database. Don't go back to running without the
  database (the volume's old license would return), and keep the volume only as the import
  source.

**Moving an existing installation to the database: upgrade a single instance first.** Set the
`DSP_DATABASE_*` variables and restart the single instance with its data volume still mounted. The first start imports
`portal-config.json`, the audit files (the chain carries on from the same head), the audit API
tokens and forwarder cursors and, when first read, the saved analysis results, and logs an
`Imported ...` line for each, and records what it imported. The audit files are copied once the
instance answers its liveness check (`/livez`), 10,000 events per transaction (about 33 s for two
million events against a local PostgreSQL in our test), while it reports not ready (`/readyz`,
with the progress in the health details) and stores no event; instances that start meanwhile
refuse audited actions (`503`) and report not ready until the copy is done. If the instance stops
half way, its next start carries on where the copy stopped. Converting audit files of the
portal's original format (before `ens-audit/1`) runs the same way, one month at a time. An instance that later finds the
database already holding a configuration or audit chain that was not imported from its own
(non-empty) files refuses to start and says how to proceed, rather than silently drop them. The
files are left as they were but are no longer read or written:
**don't go back** to running without the database afterwards (the files would miss everything
since), and back up the database instead of the data volume. Then add instances. Background tasks
running during the restart are lost, as with any restart. On Kubernetes see the chart README,
Several API replicas; the chart then uses rolling updates and a PodDisruptionBudget.

### Page banners
An optional fixed banner can be shown at the top and bottom of every page, including the login
page. It's typically used for a classification or environment marking. The banners stay visible
above dialogs and menus, and the layout is offset so no content sits underneath them. They're
configured on the API:

| variable | default | meaning |
|---|---|---|
| `BANNER_TEXT` | *(empty: off)* | Banner text, at most 200 characters |
| `BANNER_FOREGROUND` | `#ffffff` | Text color |
| `BANNER_BACKGROUND` | `#007a33` | Background color |

Colors may be `#rgb`, `#rrggbb`, `#rrggbbaa`, `rgb()`/`rgba()`/`hsl()`/`hsla()` or a CSS color
name. Any other value stops the API at startup with an error naming the setting.

### Sessions
Session controls (DISA STIG; the ENS platform baseline):

| variable | default | meaning |
|---|---|---|
| `ENS_SESSION_IDLE_TIMEOUT` | `30m` | idle timeout (a duration: `30m`, `1h`). `SESSION_TTL_MINUTES` (minutes), its older name, still works when this is not set; its default used to be 480 minutes |
| `ENS_SESSION_ADMIN_IDLE_TIMEOUT` | the idle timeout | a shorter idle timeout for administrators (STIG suggests `15m`) |
| `ENS_SESSION_ABSOLUTE_TIMEOUT` | `12h` | a session ends this long after sign-in, whatever its activity |
| `ENS_SESSION_MAX_PER_USER` | `0` (no limit) | concurrent sessions per user; signing in once more ends the **oldest** (STIG suggests `3`) |
| `GROUP_REFRESH_INTERVAL` | `5m` | how often a signed-in user's groups and administrator status are read again from the directory, checked on their next request (`0`: only at sign-in). An account that no longer exists, or that the directory marks disabled or locked (as for API tokens), ends its sessions |
| `LOGIN_MAX_FAILURES` | `8` | failed password sign-ins for one user name from one address before further attempts are refused (`429`, `auth.lockout`) (STIG suggests `3`). Each attempt is counted, atomically, before its password is tried (a success clears the count), so parallel requests can't try more. The name is compared as directories compare it (compatibility-normalized, case-insensitive), an IPv6 client by its /64; a name no user can have is refused without being counted. Of the attempts refused after the limit, the first in the window is recorded |
| `LOGIN_LOCKOUT_WINDOW` | `15m` | the window the failures are counted in, from the first; the refusal lasts until it ends. Failures are kept in the API's memory (a restart clears them; at most 50,000 name and address pairs: beyond that, counts whose window has passed and then arbitrary ones are forgotten early, with a WARN), or in the shared database (see [High availability](#high-availability-several-api-instances)) |
| `LOGIN_RATE_LIMIT_PER_MINUTE` | `30` | sign-in attempts (password, certificate, certificate auto sign-in) per client address a minute, in a burst of as many, whatever the user name; acknowledging the consent banner has a limit of its own of the same size. Checked before anything is recorded or the directory is asked; over it, `429` with `Retry-After` (auto sign-in shows the reason on the login page instead). Refusals are recorded as failed `auth.login` events collapsed per network block and minute. Counted across replicas with the shared database, an IPv6 client by its /64. Behind a proxy not in `WEB_TRUSTED_PROXIES` every user shares the proxy's limit (a WARN, at most hourly, when a private address reaches it). `0` = no limit |

Idle time counts what the user does: the web client marks its background polling (task progress,
license and audit status) with `X-DSP-Background: 1`, which keeps nothing alive, so an open but
unattended tab still times out. An expired session answers `401` with `"code": "session_expired"`
and the browser shows the sign-in page with the reason; each expiry is audited as
`auth.session-expired` with the reason `idle`, `absolute`, `concurrent`, `account-removed` or `account-disabled`.

**Sign out** ends the session on the server. If that request fails (the network dropped, the API
is restarting), the browser does not pretend: the user stays signed in and a notice says the
session is still open, with *Try again*. On a shared computer, sign out again or close the
browser before leaving.

### Health and metrics
The API uses Spring Boot's probes, which need no sign-in or license:

| path | answers |
|---|---|
| `/actuator/health/liveness` (also `/livez`) | the API itself is running |
| `/actuator/health/readiness` (also `/readyz`) | it can serve: the directory answers (`ldap`), the audit log is writable (`auditLog`; its details name audit lines dropped from stdout or the file, without making the server unready), and the data disk has 10 MB free (`diskSpace`); `503` otherwise |
| `/actuator/health` | both; details (components and errors) only for signed-in administrators |
| `/api/health` | kept for existing monitoring: always `{"ok":true}` while the API runs (liveness only) |

The web tier publishes only `/api`, so none of these is reachable from browsers. The image's
`HEALTHCHECK`, the release package's compose file and the Helm chart use readiness (and liveness
for restarts in Kubernetes).

**Prometheus** (`/actuator/prometheus`) is served only on a management port of its own:
`MANAGEMENT_SERVER_PORT` (Spring Boot's setting, unset by default; `MANAGEMENT_SERVER_ADDRESS` to
bind it, the native package uses `127.0.0.1`). Without it there is no Prometheus endpoint. On the
management port, health and Prometheus are open without sign-in, and `/livez` and `/readyz`
stay on the main port; never publish the management port to users. In the Helm chart the port is
named `metrics` on a headless Service of its own, `<release>-directory-services-portal-api-metrics`
(the chart's ServiceMonitor scrapes it), not on the API Service the web tier uses. Metrics, besides
the JVM's and Tomcat's:

| metric | |
|---|---|
| `ens_license_mode{mode}` | 1 for the mode in effect (`full`, `read_only`, `unlicensed`), 0 for the others |
| `ens_license_days_remaining` | days until the license (or its grace) ends; NaN for a perpetual license or none |
| `ens_license_clock_behind` | 1 while licenses are checked as of a later time than the clock's (see *Clock* under [Licensing](#licensing)); an administrator resets it on the license screen |
| `ens_audit_events_total{category,outcome}` | audit events stored |
| `ens_audit_forward_failures_total{output}` | failed deliveries to `splunk` or `syslog` |
| `ens_audit_output_dropped_total` | audit lines not written to stdout or `ENS_AUDIT_FILE` because those outputs were blocked (the store keeps every event) |
| `ens_auth_attempts_total{method,outcome}` | sign-ins (`password`, `x509`) by outcome (`success`, `failure`, `denied`) |
| `ens_dsp_ldap_operation_seconds{operation,outcome}` | LDAP operations (`search`, `scan`, `get`, `add`, `modify`, `rename`, `delete`, `bind`, `schema`, `ping`), timed; `failure` when one failed |
| `ens_dsp_ldap_pool_available` | idle connections in the service account's pool |
| `ens_dsp_ldap_pool_max` | the pool's size (`LDAP_POOL_SIZE`) |
| `ens_dsp_ldap_pool_connections_opened_total`, `..._closed_defunct_total`, `..._closed_expired_total` | connections the pool opened, closed as broken, and replaced for their age |
| `ens_dsp_ldap_pool_checkouts_waited_total`, `ens_dsp_ldap_pool_checkouts_failed_total` | times a request waited for a pooled connection, and times none came in time |
| `ens_dsp_entry_list_pages_total{sorted}` | list view pages, sorted by the `directory` (server-side sort and virtual list view) or by the `portal` |
| `ens_dsp_entry_writes_total{operation,outcome}` | entry `create`, `update` and `delete` through the portal (`success`, `failure`, `denied`) |

**Logs**: `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs` (Spring Boot's setting) writes log lines as JSON
in the Elastic Common Schema; the Helm chart does by default (`logFormat: json`). Audit events on
stdout stay `ens-audit/1` JSON lines either way.

### Notice and consent banner
For DoD systems (DISA STIG), the portal can show the standard USG notice-and-consent banner before
sign-in. The login page shows it with an **I agree** button, and the API enforces it: while it is
enabled, no sign-in of any kind (password, certificate, certificate auto-login) succeeds until
this browser session has acknowledged it. The acknowledgement is kept in the session and is
audited as `auth.consent-acknowledged` (authentication, success, with the client address); a
sign-in attempted without it is refused (`403`, `"code": "consent_required"`) and audited as an
`auth.login` denial with `details.reasonCode=consent_required`. Signing out ends the session, so
the banner comes before every sign-in. `POST /api/auth/consent` (with `X-DSP-Request: 1`) and the
banner's text in `/api/info` are reachable without signing in.

| variable | default | meaning |
|---|---|---|
| `ENS_CONSENT_BANNER_ENABLED` | `false` | show and enforce the banner |
| `ENS_CONSENT_BANNER_TITLE` | `U.S. Government (USG) Information System (IS) Notice and Consent` | |
| `ENS_CONSENT_BANNER_TEXT` | the standard DoD notice-and-consent text | plain text; blank lines separate paragraphs, paragraphs starting with `- ` are list items |
| `ENS_CONSENT_BANNER_FILE` | | read the text from this file instead (wins over `_TEXT`); the API does not start if it can't read it |

Exempt, because they are not browser sessions: the audit pull API (`/api/audit/**`, bearer
tokens), the health probes (`/actuator/health/**`, `/livez`, `/readyz`, `/api/health`) and the
Prometheus endpoint on the management port.

### Security headers and cookies
Every response carries the ENS baseline security headers: the web tier (nginx) sends them for the
client's pages and in place of the API's own on `/api`, and the API sends them on its own
responses for anyone who reaches it directly:

- `Content-Security-Policy: default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'; object-src 'none'`
  (the client has no inline scripts or event handlers)
- `Strict-Transport-Security: max-age=31536000; includeSubDomains` on HTTPS: always with the
  mTLS config, behind a TLS-terminating proxy when it sends `X-Forwarded-Proto: https`, and from the
  API on secure requests (direct TLS, or behind a proxy with `SERVER_FORWARD_HEADERS_STRATEGY=framework`)
- `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`,
  `Referrer-Policy: strict-origin-when-cross-origin`,
  `Permissions-Policy: camera=(), microphone=(), geolocation=(), payment=()`

| variable | default | meaning |
|---|---|---|
| `ENS_CSP_REPORT_ONLY` | `false` | `true` sends `Content-Security-Policy-Report-Only` instead (API and web image): an escape hatch for a page the policy breaks. Report it, and turn this off again |
| `ENS_COOKIE_SECURE` | `false` | Always mark the session cookie (`DSP_SESSION`) `Secure`, for TLS terminated at a proxy. Over direct TLS it is `Secure` anyway. `COOKIE_SECURE` is the older name and still works |
| `SERVER_FORWARD_HEADERS_STRATEGY` | `none` | Spring Boot's own setting: `framework` behind a proxy that overwrites `X-Forwarded-*` (the web tier does; every package sets it). `FORWARD_HEADERS_STRATEGY` is the older name and still works. With `framework`, the API believes `Forwarded` and `X-Forwarded-*` (the client's address, scheme and host) only from a request that carries the proxy secret (`X-DSP-Proxy-Secret`, the value of `X509_PROXY_SECRET_FILE` or `X509_PROXY_SECRET`, which the web tier sends with every request) or comes from an address in `API_TRUSTED_PROXIES`. From anyone else they are removed, the request counts as coming from the address it came from, and the API log says so (once in 10 minutes per address). With neither a secret nor a list set, they are believed from anyone who reaches the API port, as in earlier releases; the API warns when it starts. A secret file that is named but empty or unreadable is not "no secret": until it can be read the headers are believed only from `API_TRUSTED_PROXIES`. A range in that list matches addresses of its own family only (an IPv6 range never an IPv4 peer) |
| `API_TRUSTED_PROXIES` | | addresses or CIDR ranges, separated by `;`, of proxies of your own in front of the API, other than the portal's web tier, whose `X-Forwarded-*` the API believes: for a proxy that cannot send the proxy secret. Normally empty. The API does not start with an entry that is not an address or a range. Helm: `api.trustedProxies` |
| `WEB_TRUSTED_PROXIES` | | web tier (and the API, which only warns without it): addresses or CIDRs, comma-separated, of proxies in front of the web tier (an ingress controller's pod CIDR, a load balancer, a TLS proxy on the Docker host as the web container sees it) whose `X-Forwarded-For` names the client. nginx then takes the client's address from it (`set_real_ip_from`, `real_ip_recursive`) and forwards that to the API. Unset, everyone behind such a proxy has its address, for the per-address limits and the audit trail alike. List only proxies; `0.0.0.0/0` is refused. Helm: `web.trustedProxies`; native package: in `portal.env`, then run `install.sh` again |
| `WEB_SIGN_IN_LIMIT_PER_MINUTE` | `60` | web tier: sign-in requests (`/api/auth/login`, `/x509`, `/consent`) per client address a minute it passes to the API, in a burst of as many (nginx `limit_req`); over it, `429` without reaching the API. An IPv6 client counts by its /64 network, as in the API, so one subscriber's choice of addresses is one client. `0` = no limit there. Keep it at least twice `LOGIN_RATE_LIMIT_PER_MINUTE`, so the API, which audits refusals, normally answers first. Helm: `web.signInLimitPerMinute` |
| `WEB_SSO_LIMIT_PER_MINUTE` | `1200` | web tier: single sign-on requests (`/api/auth/sso/`: starts, returns from the provider, the SAML endpoints) per client address a minute it passes to the API, in a burst of as many (nginx `limit_req`; an IPv6 client by its /64 network); over it the browser is sent back to the login page (`sso_error=busy`) without reaching the API. `0` = no limit there. Keep it at least twice `SSO_START_LIMIT_PER_MINUTE` (a sign-on is a start and a return, which the API counts apart), so the API, which audits refusals, normally answers first. Helm: `web.ssoLimitPerMinute`; the native package's nginx site has 1200 written in |

The session cookie is `HttpOnly` and `SameSite=Strict` (stricter than the baseline's `Lax`; the
browser only ever reaches the API through the same origin).

## FIPS 140-3

The portal brings no cryptography of its own: the API uses the platform JDK's providers (JCA/JSSE)
and the web tier the system's OpenSSL. On a FIPS-enabled RHEL 9 host (`fips=1`), the UBI 9 images
(`openjdk-21-runtime`, `nginx-126`) follow the host into FIPS mode, so these use the RHEL FIPS
140-3 validated modules: TLS to the directory (LDAPS, StartTLS), to Splunk HEC and syslog (TLS),
HTTPS and client-certificate verification in nginx or in the API (`mtls` profile), certificate
path validation and OCSP/CRL signature checks, and the audit chain's SHA-256. The native package
uses the host's Java 21: install RHEL's `java-21-openjdk-headless` on a FIPS-enabled host. (OCSP
requests identify the certificate by a SHA-1 hash of its issuer, as RFC 6960 responders expect;
that is an identifier, not a signature. BouncyCastle is used by the tests only.)

Not FIPS (or STIG) appropriate, for test setups only; the API logs a warning at startup when one
is on:

- `LDAP_TLS_REJECT_UNAUTHORIZED=false`: trusts any directory server certificate. Give the API a
  trust store with the directory's CA instead.
- `ENS_AUDIT_SPLUNK_INSECURE=true`: trusts any Splunk HEC certificate.

### License verification under FIPS

A Java runtime in FIPS mode has no Ed25519 (Red Hat's OpenJDK on a `fips=1` host, BouncyCastle
FIPS in approved-only mode), so it cannot check an Ed25519 license signature. From this release
the API also trusts the ENS production **ECDSA P-256** key (key id `e0a2e4ff9c4f5bfc`), which FIPS
runtimes verify, and the license library (`ens-license` 1.2.0) accepts a license file carrying
either signature or both:

- A license file signed with both keys (what the ENS portal issues once P-256 signing is on for
  your account) works on every host, FIPS or not.
- A license file issued **before ENS enabled P-256 signing** carries only the Ed25519 signature.
  It keeps working on hosts without FIPS mode; on a FIPS host the API refuses it (`UNSUPPORTED_ALGORITHM`: "signed only
  with Ed25519, which this Java runtime does not provide"). Download the license again from
  your account on the ENS portal (a re-signed copy with the P-256 signature) and install it as
  usual (`./portal.sh license <file>`, the license screen, or the license volume/PVC).
- Upgrading needs no other change: the Ed25519 key stays trusted and existing license files and
  state are read as before.

## Security notes
- LDAP filters are built with the UnboundID filter API, which escapes every user-supplied value.
  Admin-configured filter templates get their values escaped with `Filter.encodeValue`. DNs are
  parsed and built with RFC 4514 escaping, and namespace checks compare parsed DNs.
- Writes are limited to the form's writable fields. The server re-checks required fields,
  single-value rules, options, formats and patterns (`FormValidator`, which mirrors the client
  rules in `shared/`).
- Password attributes are never returned to the browser. Empty passwords are rejected before
  any bind, so anonymous binds can't be used to log in.
- Certificate sign-in validates the certificate (dates, key usage, issuer allowlist, chain and
  revocation) before mapping it to exactly one directory user. Forwarded certificate headers are
  only honoured from trusted proxy addresses that also send the proxy secret
  (`X-DSP-Proxy-Secret`, compared in constant time); without the secret and a trusted CA file
  the API does not start in header mode.
- The web proxy overwrites `X-Forwarded-For` (clients can't spoof their address, which login
  throttling relies on; only the proxies in `WEB_TRUSTED_PROXIES` may name the client) and `X-DSP-Proxy-Secret`, and always replaces or removes the client
  certificate header. The API is not published in Docker Compose, so only the proxy can reach it.
  Where something else can reach the API port (another pod in a cluster without a NetworkPolicy,
  a process on the host of a native installation), the API does not take its word for the client's
  address: `X-Forwarded-*` counts only with the proxy secret or from `API_TRUSTED_PROXIES` (see
  `SERVER_FORWARD_HEADERS_STRATEGY` above).
- Sessions are Spring Security `HttpSession`s in a `DSP_SESSION` cookie (`HttpOnly`,
  `SameSite=Strict`, `Secure` over TLS or when `ENS_COOKIE_SECURE=true`). The session ID is rotated at login,
  and every state-changing request must carry the `X-DSP-Request` header (CSRF defence).
  `/api/admin/**` requires `ROLE_ADMIN`, read again from the directory every
  `GROUP_REFRESH_INTERVAL`. Failed logins are throttled (`LOGIN_MAX_FAILURES`), and sessions time
  out (see [Sessions](#sessions)). A sign-in the directory refuses for any reason (a wrong
  password, a locked or inactivated account, a password that must be changed) gets the same 401
  and counts as a failure; the directory's answer is in the `auth.login` event
  (`details.directoryAnswer`), not in the response. When the directory can't be asked at all, or
  answers the sign-in with an error of its own (an operations or protocol error, busy,
  unavailable, a limit it ran into, or an exchange that broke off), the answer is 503
  (`directory_unavailable`), nothing is counted, and no host name or other detail of the
  directory is in it; an error of the directory for someone not signed in is likewise
  answered with a fixed sentence and logged in full.
- Sessions are held in server memory, or with `DSP_DATABASE_URL` in the shared database (Spring
  Session JDBC; see [High availability](#high-availability-several-api-instances)). Run a single
  instance without the database.
- Single sign-on maps the provider's assertion to one directory entry and never takes a role from
  the provider unless `SSO_*_ADMIN_GROUPS` says so; see [Single sign-on](#single-sign-on-openid-connect-saml-20)
  for what is validated.
- Metrics and analyses read through the same permission checks as browsing (see
  [Metrics](#metrics)); comparisons and quality checks are for administrators only.
- **Every directory's administrators administer the whole portal.** With several directories,
  each one's `ADMIN_USERS` / `ADMIN_GROUPS` name portal administrators: whoever controls a
  secondary directory's administrators group (or can create an entry its `ADMIN_USERS` names)
  can make portal administrators. Connect only directories you trust as much as the primary for
  this, or leave their administrator settings empty.
- **Certificate revocation is checked at sign-in only, and only for the user's certificate.** A
  session started before a certificate was revoked lasts until it ends (idle or absolute
  timeout), and intermediate CAs are not checked for revocation: should one be revoked, stop
  trusting it (take it out of `X509_TRUSTED_CA_FILE`, or its DN out of `ENS_X509_ALLOWED_ISSUERS`)
  and restart.
- **While the directory can't be read, signed-in users keep the rights they had.** The group
  refresh (`GROUP_REFRESH_INTERVAL`) keeps them and tries again one interval later, rather than
  ending sessions during an outage; the session's absolute timeout bounds how long.
- **`X509_EDGE_TERMINATION=true` trusts the certificate header from the proxy in front of the web
  tier.** That proxy must verify client certificates and always set or remove `X509_HEADER`, and
  nothing else may be able to reach the web tier.
- **Two Jackson generations.** The API uses Jackson 3 (`tools.jackson`); OpenSAML, for SAML
  sign-on, brings Jackson 2 (`com.fasterxml.jackson`, 2.21.x) as well. Both are in the API jar and
  scanned by CI (`dependencies.yml`); follow advisories for both until OpenSAML moves to Jackson 3.
- Changes, sign-ins and denials are recorded in the [audit log](#audit-logging). Treat the audit
  files, exports and API tokens as sensitive: they hold the values that were changed and the
  names people tried to sign in with.

## Development

This section is for contributors. None of it is an installation method: customers install the
release package or the Helm chart (see [Install](#install)).

### Quick start (demo directory, no LDAP server needed)

Requirements: Java 21 and Node.js 20+. Maven is not needed; the backend ships the Maven wrapper.

```bash
npm install
npm run dev            # API on :3001, web client on http://localhost:5173 (proxies /api)
```

In demo mode (the default, `DIRECTORY_MODE=memory`; `npm run dev` and `npm start` set `DEMO_MODE=true`,
without which the API refuses that mode unless it listens on loopback only) the backend starts an **embedded LDAP server**
(UnboundID in-memory directory) on a loopback port. The portal talks to it over the LDAP protocol,
exactly as it would to a production server. The demo server loads the standard schema, a
non-standard `acme*` schema (`acmePerson`, `acmeDevice`, `acmePartner`), about ten people, groups
and devices, plus example forms, directories and permissions. Every demo password is `password`:

| user    | what they see                                                              |
|---------|----------------------------------------------------------------------------|
| `admin` | administrator: everything, including the admin pages                        |
| `erin`  | HR group: can edit Staff Directory                                          |
| `dave`  | helpdesk group: can edit Devices                                            |
| `alice` | engineering: can view Staff, has a user grant to view Devices, self-service |
| `bob`   | can view Partners; white pages and groups only otherwise                    |
| `frank` | external partner (ou=partners)                                              |

The API needs an ENS license in demo mode too: without one you sign in and land on the license
screen. Download an evaluation license from the ENS licensing portal and upload it there (as
`admin`); it is kept in `backend/data/ens-license`.

Production build without Docker: `npm run build && npm start`. This builds `web/dist` and
`backend/target/directory-services-portal.jar`, then runs the API on :3001 and serves the client
on http://localhost:8080 with `vite preview`, which forwards `/api`. In a real deployment, serve
`web/dist` from any web server that routes `/api` to the API and falls back to `index.html` for
other paths. `web/nginx/templates/default.conf.template` is a ready-made example.

### Demo compose file (embedded demo directory, no ports)

`docker-compose.demo.yml` runs the same demo in containers, built from this repository: `web`
(the visitor's entry point, nginx on port 8080) and `api` in memory mode (`DIRECTORY_MODE=memory`,
`DEMO_MODE=true`, `SEED_DEMO_CONFIG=true`), plus the one-shot `license-init`. There is no OpenLDAP container: memory
mode runs the embedded demo directory inside the API, with the users in the table above.

```bash
docker compose -f docker-compose.demo.yml -p dsp-demo up --build
docker compose -f docker-compose.demo.yml -p dsp-demo down -v     # reset, license included
```

**It publishes no port.** The demo's credentials are public, printed on its sign-in page, so
binding it to the host's interfaces is something you choose rather than a default. Reach
`web:8080` either with a reverse proxy attached to the `dsp-demo_demo` network, or with an
override file of your own that publishes it (the file's header shows one, on `127.0.0.1:8080`).
Use `-p` as above so the demo never shares a network or volumes with `docker-compose.yml`. It
works with Docker and with podman-compose. The license: upload it on the license screen as
`admin`, or save it as `license/license.lic` before `up` for `license-init` to copy into the
`demo-license` volume.

### Docker Compose (demo stack in the source tree)

For development and demos only; customers use the release package or the Helm chart.

`docker compose up --build` starts three services (plus the one-shot `license-init`). **None of them publishes a port on the host.**
To open the portal, either route a reverse proxy on the compose network to `web:8080`, or uncomment
the `ports` entry of the `web` service and open http://localhost:8181.

| service | image | published |
|---|---|---|
| `web` | `web/Dockerfile`: nginx (UBI 9 `nginx-126`) serving the React client on port 8080, proxying `/api` to `api` (`API_URL`) | no (uncomment `8181`) |
| `api` | `backend/Dockerfile`: the Spring Boot API (UBI 9 `openjdk-21-runtime`) on port 3001 | no (uncomment `3001` to call it directly) |
| `openldap` | `deploy/openldap`: Ubuntu's `slapd`, built locally (amd64 and arm64, incl. Apple Silicon) | no (uncomment `1389`) |
| `license-init` | the API image: copies `./license/license.lic` into the `ens-license` volume if it has none, then exits | no |

OpenLDAP is loaded with the same demo organisation, ACME schema and **default credentials as
the built-in demo**: `admin` / `password` (administrator), or `alice`, `bob`, `erin`, `dave`,
`frank` with password `password`. The example directories and permissions are seeded too.

The demo needs an ENS license (download an evaluation license from the ENS licensing portal):
upload it on the license screen after signing in as `admin`, or save it as `license/license.lic`
before `docker compose up`; the one-shot `license-init` service copies it into the `ens-license`
volume when that has no license yet. The volume keeps the license and the installation id
(`docker compose down -v` deletes them).

- The `web` and `api` images are built on Red Hat Universal Base Image 9
  (`registry.access.redhat.com/ubi9/...`: `nodejs-22` and `openjdk-21` to build, `nginx-126` and
  `openjdk-21-runtime` to run). Both run as unprivileged users (uid 1001 and 185, group 0) and
  listen on unprivileged ports, so they also run under an arbitrary UID (OpenShift `restricted`).
  The demo `openldap` image stays on Ubuntu because RHEL 9 no longer ships the OpenLDAP server.
- Building the `web` and `api` images applies the latest Red Hat updates to their runtime layers
  (`yum update`, or `microdnf update` on the minimal Java image), so the build needs access to
  the UBI repositories (`cdn-ubi.redhat.com`). Rebuild regularly to pick up security fixes. The
  base images are pinned by digest (Dependabot proposes new ones).

- The LDIF in `deploy/openldap/ldif` is only loaded into an empty directory. Run
  `docker compose down -v` after changing it, or if you started the stack from an older version.
- The API trusts `X-Forwarded-*` headers from the proxy (`SERVER_FORWARD_HEADERS_STRATEGY=framework`; the
  `api` service is reachable only from the compose network). It therefore sees real client addresses, which login throttling relies on.
- If a container fails to start, `docker compose logs <service>` shows why.
- The web container looks up the API (`API_URL`) with the container runtime's own DNS server, the
  first `nameserver` in its `/etc/resolv.conf` (Docker `127.0.0.11`, Podman's aardvark-dns).
  Other listed servers (Podman adds the host's) don't know service names, so they are not used.
  Set `NGINX_LOCAL_RESOLVERS` on the web service to choose the server yourself. In Kubernetes,
  give `API_URL` a fully qualified service name, because nginx doesn't apply search domains.
- Requests may carry up to 32 KB of headers (`MAX_HTTP_REQUEST_HEADER_SIZE` on the API), which
  leaves room for large single-sign-on cookies.

### Building the images

The production images (the license is never baked into them):

```bash
docker build -t directory-services-portal-api:0.1.0 backend
docker run -d --name dsp-api -p 3001:3001 -v dsp-data:/data -v dsp-license:/var/lib/ens/directory-portal \
  -e DIRECTORY_MODE=ldap -e LDAP_URL=ldaps://ldap.example.com:636 ... \
  directory-services-portal-api:0.1.0
# then upload the license on the license screen, or copy it into the volume:
docker exec -i dsp-api sh -c 'cat > /var/lib/ens/directory-portal/license.lic' < acme.lic
# JAVA_OPTS defaults to -XX:+UseG1GC -XX:MaxRAMPercentage=60.0 -XX:+ExitOnOutOfMemoryError:
# the G1 collector, a heap of 60% of the container's memory limit (the JVM uses another 350 to
# 460 MB outside it), and a JVM out of heap stops (exit code 3) so that --restart, Compose or
# Kubernetes starts it again. If you set JAVA_OPTS yourself, repeat what you keep.
```

### Building deployment packages

`scripts/package.sh` (or `npm run package`) builds a standalone package: one archive with
everything a host needs, without the source tree, build tools or internet access.

```bash
scripts/package.sh                          # dist/directory-services-portal-<version>-docker.tar.gz
scripts/package.sh --with-openldap          # ... including the demo OpenLDAP image
scripts/package.sh --target native          # jar + web client + systemd unit + nginx site (no Docker)
scripts/package.sh --registry reg.example.com/dsp --push --no-images   # images in your registry
```

CI builds the release packages with `scripts/release-bundle.sh` (see [Releases](#releases));
`scripts/package.sh` builds the same packages locally, for testing them. The **docker** package
holds the images (`docker save`), compose files that use them, every setting in one documented
`.env`, `install.sh`, `upgrade.sh` and `portal.sh`. The **native** package installs the API as a
systemd service (Java 21+, listening on 127.0.0.1:3001 only) and the client behind nginx. Each
package has its own README (templates in `deploy/package/`), a `VERSION` and `SHA256SUMS`, which
the installers verify; the archive gets a `.sha256` file.

The version defaults to the `package.json` version plus the git revision (`--version` to set
it). Builds behind a proxy or with a corporate CA can pass `DOCKER_BUILD_ARGS`, or alternative
Dockerfiles in `API_DOCKERFILE` / `WEB_DOCKERFILE`. `--api-image` / `--web-image` package
images that are already built (by reference, e.g. `ghcr.io/winllc/directory-services-portal-api:1.2.3`)
instead of building them; with `--target native` they supply the jar and the web client (this is
how CI builds the native package from the images it tested).

### Helm chart

```bash
helm lint --strict deploy/helm/directory-services-portal -f deploy/helm/directory-services-portal/ci/default-values.yaml
helm template dsp deploy/helm/directory-services-portal -f deploy/helm/directory-services-portal/ci/mtls-values.yaml
```

### Tests and layout

```bash
npm test            # backend: JUnit + MockMvc against the embedded LDAP server; web: Vitest
npm run typecheck   # shared + web TypeScript
npm run test:a11y -w web   # axe-core accessibility checks (after npm run build -w web)
npm run build       # web bundle + Spring Boot jar
cd backend && ./mvnw spring-boot:run   # API only
```

Layout:
- `backend/`: the Spring Boot service, package `com.winllc.dsp`:
  - `ldap/`: gateway, embedded demo server, DN and schema helpers
  - `schema/`: schema service, index and form linter
  - `service/`: auth, permissions, entries and validation
  - `web/`: REST controllers and DTOs
  - `store/`: the JSON config store
  - `x509/`: client-certificate parsing, validation and user mapping
  - `integration/`: the integration API (`/api/v1`), API tokens, rate limit and OpenAPI setup
  - `webhooks/`: webhooks, the SSRF guard, signed delivery and the delivery log
  - `transfer/`: CSV and LDIF export and import
  - `metrics/`: metric widgets, aggregation engine and the out-of-the-box overviews
  - `analysis/`: directory comparisons and data-quality checks, and their stored results
  - `jobs/`: background tasks (worker pools, progress, cancellation)
  - `config/`: security and SPA serving
- `shared/`: TypeScript types, DN utilities, validation and schema helpers used by the client.
- `web/`: the React client (`src/pages` for user, metrics and admin pages, `src/components`,
  including the SVG charts in `src/components/charts`), with
  `web/Dockerfile` and its nginx setup in `web/nginx/` (`nginx.conf`, the server `templates`
  and `entrypoint.sh`, which renders them at start).
- `backend/Dockerfile`: the API image. `deploy/openldap/`: the demo OpenLDAP image.
- `scripts/release-bundle.sh`: the customer release bundle (docker and native packages, Helm
  chart, SBOMs, checksums).
- `deploy/helm/directory-services-portal/`: the Helm chart (its `ci/` values files are what CI
  lints and validates).
- `scripts/package.sh` and `deploy/package/`: the standalone deployment packages (templates for
  their compose files, installers and READMEs).
